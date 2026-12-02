"""Durable model candidates and release history, keyed by tenant and feature version."""

from __future__ import annotations

import hashlib
import json
import logging
import math
import sqlite3
from threading import RLock

from app.additive_shape import ARTIFACT_KIND as ADDITIVE_SHAPE_KIND
from app.model import Model, ModelSnapshot
from app.schemas import Thresholds, feature_dimensions
from app.train import TrainedModel, artifact_bytes, predictor_from_artifact

logger = logging.getLogger(__name__)

_SCHEMA = """
CREATE TABLE IF NOT EXISTS model_artifacts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    tenant_id TEXT NOT NULL,
    feature_version INTEGER NOT NULL,
    model_id TEXT NOT NULL,
    dataset_id TEXT NOT NULL,
    trainer TEXT NOT NULL,
    payload BLOB NOT NULL,
    digest TEXT NOT NULL,
    source_tenant TEXT,
    blocked INTEGER NOT NULL DEFAULT 0,
    UNIQUE (tenant_id, feature_version, model_id)
);
CREATE TABLE IF NOT EXISTS model_releases (
    generation INTEGER PRIMARY KEY AUTOINCREMENT,
    tenant_id TEXT NOT NULL,
    feature_version INTEGER NOT NULL,
    artifact_id INTEGER NOT NULL REFERENCES model_artifacts(id),
    reason TEXT NOT NULL,
    released_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS model_releases_by_scope
    ON model_releases(tenant_id, feature_version, generation);
CREATE TABLE IF NOT EXISTS training_checkpoints (
    tenant_id TEXT NOT NULL,
    feature_version INTEGER NOT NULL,
    trainer TEXT NOT NULL,
    revision INTEGER NOT NULL,
    PRIMARY KEY (tenant_id, feature_version, trainer)
);
"""


def dataset_was_trained(connection: sqlite3.Connection, tenant_id: str, version: int,
                        dataset_id: str, trainer: str) -> bool:
    return connection.execute(
        "SELECT 1 FROM model_artifacts WHERE tenant_id = ? AND feature_version = ?"
        " AND dataset_id = ? AND trainer = ? AND source_tenant IS NULL",
        (tenant_id, version, dataset_id, trainer),
    ).fetchone() is not None


class Deployments:
    def __init__(self, path: str) -> None:
        self._lock = RLock()
        self._db = sqlite3.connect(path, check_same_thread=False)
        self._db.row_factory = sqlite3.Row
        self._db.executescript(_SCHEMA)
        self._active: dict[tuple[str, int], ModelSnapshot] = {}
        self._candidates: dict[tuple[str, int], ModelSnapshot] = {}
        artifact_rows = self._db.execute(
            "SELECT * FROM model_artifacts WHERE blocked = 0 ORDER BY id DESC"
        )
        for row in artifact_rows:
            scope = (row["tenant_id"], row["feature_version"])
            if scope not in self._candidates:
                try:
                    self._candidates[scope] = self._from_row(row, row["id"])
                except Exception:
                    logger.exception("cannot load candidate %s for scope %s", row["model_id"], scope)
        releases = self._db.execute(
            "SELECT a.*, r.generation FROM model_releases r"
            " JOIN model_artifacts a ON a.id = r.artifact_id WHERE a.blocked = 0"
            " ORDER BY r.generation DESC"
        )
        for row in releases:
            scope = (row["tenant_id"], row["feature_version"])
            if scope not in self._active:
                try:
                    self._active[scope] = self._from_row(row, row["generation"])
                except Exception:
                    logger.exception("cannot load release %s for scope %s", row["model_id"], scope)

    def snapshot(self, tenant_id: str, feature_version: int = 1, shadow: bool = False) -> ModelSnapshot | None:
        with self._lock:
            slots = self._candidates if shadow else self._active
            return slots.get((tenant_id, feature_version))

    def active(self) -> dict[tuple[str, int], ModelSnapshot]:
        with self._lock:
            return dict(self._active)

    def seen_dataset(self, tenant_id: str, version: int, dataset_id: str, trainer: str) -> bool:
        with self._lock:
            return dataset_was_trained(self._db, tenant_id, version, dataset_id, trainer)

    def pending_training_revision(self, tenant_id: str, version: int, trainer: str) -> int | None:
        with self._lock:
            current, inspected = self._db.execute(
                "SELECT COALESCE((SELECT revision FROM training_revisions WHERE tenant_id = ?1"
                " AND feature_version = ?2), 0),"
                " (SELECT revision FROM training_checkpoints WHERE tenant_id = ?1"
                " AND feature_version = ?2 AND trainer = ?3)",
                (tenant_id, version, trainer),
            ).fetchone()
            return None if current == inspected else int(current)

    def finish_training(self, tenant_id: str, version: int, trainer: str, revision: int,
                        model: TrainedModel | None) -> ModelSnapshot | None:
        """Record the inspected snapshot, atomically with any new candidate."""
        if model is not None:
            if model.trainer_name != trainer:
                raise ValueError("worker returned a model for a different trainer")
            return self._stage(tenant_id, version, model, training_revision=revision)
        with self._lock, self._db:
            self._checkpoint(tenant_id, version, trainer, revision)
        return None

    def _checkpoint(self, tenant_id: str, version: int, trainer: str, revision: int) -> bool:
        cursor = self._db.execute(
            "INSERT INTO training_checkpoints (tenant_id, feature_version, trainer, revision) VALUES (?, ?, ?, ?)"
            " ON CONFLICT (tenant_id, feature_version, trainer) DO UPDATE SET revision = excluded.revision"
            " WHERE excluded.revision >= training_checkpoints.revision",
            (tenant_id, version, trainer, revision),
        )
        return cursor.rowcount != 0

    def stage(self, tenant_id: str, version: int, model: TrainedModel) -> ModelSnapshot:
        """Validate the predictor before it can become a shadow candidate."""
        snapshot = self._stage(tenant_id, version, model)
        assert snapshot is not None
        return snapshot

    def _stage(self, tenant_id: str, version: int, model: TrainedModel,
               *, training_revision: int | None = None) -> ModelSnapshot | None:
        payload = artifact_bytes(model)
        snapshot = self._validate(model, version, 0)
        with self._lock:
            with self._db:
                if training_revision is not None:
                    if not self._checkpoint(tenant_id, version, model.trainer_name, training_revision):
                        return None
                    if dataset_was_trained(self._db, tenant_id, version, model.dataset_id, model.trainer_name):
                        return None
                record = self._add(tenant_id, version, model, payload, None)
            snapshot = ModelSnapshot(snapshot.model, snapshot.scorer, record["id"])
            if not record["blocked"]:
                scope = (tenant_id, version)
                last = self._candidates.get(scope)
                if last is None or snapshot.generation >= last.generation:
                    self._candidates[scope] = snapshot
            return snapshot

    def promote(self, tenant_id: str, version: int, model_id: str, reason: str,
                source_tenant: str | None = None) -> ModelSnapshot:
        scope = (tenant_id, version)
        if source_tenant == tenant_id:
            source_tenant = None
        with self._lock:
            row = self._find(source_tenant or tenant_id, version, model_id)
            if row is None:
                raise KeyError(model_id)
            if row["blocked"]:
                raise ValueError("candidate was rolled back")
            if source_tenant is not None:
                source_active = self._active.get((source_tenant, version))
                if source_active is None or source_active.model.model_id != model_id:
                    raise ValueError("shared model must be an active source release")
            snapshot = self._from_row(row, 0)
            current = self._active.get(scope)
            if current is not None and current.model.model_id == model_id:
                return current
            with self._db:
                if source_tenant is not None:
                    row = self._add(tenant_id, version, self._read_model(row), row["payload"], source_tenant)
                    if row["blocked"]:
                        raise ValueError("candidate was rolled back in this tenant")
                generation = self._release(scope, row["id"], reason)
            active = ModelSnapshot(snapshot.model, snapshot.scorer, generation)
            self._active[scope] = active
            return active

    def rollback(self, tenant_id: str, version: int, reason: str,
                 expected_generation: int | None = None) -> ModelSnapshot | None:
        scope = (tenant_id, version)
        with self._lock:
            current = self._active.get(scope)
            if current is None or expected_generation not in (None, current.generation):
                return None
            failed = self._find(tenant_id, version, current.model.model_id)
            previous = self._db.execute(
                "SELECT a.* FROM model_releases r JOIN model_artifacts a ON a.id = r.artifact_id"
                " WHERE r.tenant_id = ? AND r.feature_version = ? AND a.blocked = 0 AND a.id != ?"
                " ORDER BY r.generation DESC LIMIT 1", (*scope, failed["id"]),
            ).fetchone()
            if previous is None:
                return None
            snapshot = self._from_row(previous, 0)
            with self._db:
                self._db.execute("UPDATE model_artifacts SET blocked = 1 WHERE id = ?", (failed["id"],))
                generation = self._release(scope, previous["id"], reason)
            active = ModelSnapshot(snapshot.model, snapshot.scorer, generation)
            self._active[scope] = active
            candidate = self._candidates.get(scope)
            if candidate is not None and candidate.model.model_id == current.model.model_id:
                self._candidates[scope] = ModelSnapshot(snapshot.model, snapshot.scorer, previous["id"])
            return active

    def history(self, tenant_id: str | None = None, version: int | None = None) -> list[dict]:
        with self._lock:
            rows = self._db.execute(
                "SELECT a.*, (SELECT MAX(r.generation) FROM model_releases r WHERE r.artifact_id = a.id)"
                " AS last_release FROM model_artifacts a"
                " WHERE (? IS NULL OR tenant_id = ?) AND (? IS NULL OR feature_version = ?) ORDER BY a.id DESC",
                (tenant_id, tenant_id, version, version),
            ).fetchall()
            history = []
            for row in rows:
                scope = (row["tenant_id"], row["feature_version"])
                active = self._active.get(scope)
                model = self._read_model(row)
                history.append({
                    "model_id": model.model_id,
                    "dataset_id": model.dataset_id,
                    "calibration_id": model.calibration_id,
                    "trainer": model.trainer_name,
                    "tenant_id": scope[0],
                    "feature_version": scope[1],
                    "source_tenant": row["source_tenant"],
                    "active": active is not None and active.model.model_id == model.model_id,
                    "generation": row["last_release"],
                    "rolled_back": bool(row["blocked"]),
                    **model.thresholds.model_dump(),
                })
            return history

    def releases(self) -> list[dict]:
        with self._lock:
            return [dict(row) for row in self._db.execute(
                "SELECT r.tenant_id, r.feature_version, r.generation, a.model_id, r.reason, r.released_at"
                " FROM model_releases r JOIN model_artifacts a ON a.id = r.artifact_id"
                " ORDER BY r.generation DESC LIMIT 100"
            ).fetchall()]

    def close(self) -> None:
        with self._lock:
            self._db.close()

    def _add(self, tenant_id: str, version: int, model: TrainedModel,
             payload: bytes, source_tenant: str | None) -> sqlite3.Row:
        digest = hashlib.sha256(payload).hexdigest()
        self._db.execute(
            "INSERT OR IGNORE INTO model_artifacts"
            " (tenant_id, feature_version, model_id, dataset_id, trainer, payload, digest, source_tenant)"
            " VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (tenant_id, version, model.model_id, model.dataset_id, model.trainer_name, payload, digest, source_tenant),
        )
        row = self._find(tenant_id, version, model.model_id)
        if row["digest"] != digest:
            raise ValueError("different artifacts have the same model ID")
        return row

    def _find(self, tenant_id: str, version: int, model_id: str) -> sqlite3.Row | None:
        return self._db.execute(
            "SELECT * FROM model_artifacts WHERE tenant_id = ? AND feature_version = ? AND model_id = ?",
            (tenant_id, version, model_id),
        ).fetchone()

    def _release(self, scope: tuple[str, int], artifact_id: int, reason: str) -> int:
        cursor = self._db.execute(
            "INSERT INTO model_releases (tenant_id, feature_version, artifact_id, reason) VALUES (?, ?, ?, ?)",
            (*scope, artifact_id, reason),
        )
        return int(cursor.lastrowid)

    @staticmethod
    def _read_model(row: sqlite3.Row) -> TrainedModel:
        payload = row["payload"]
        if hashlib.sha256(payload).hexdigest() != row["digest"]:
            raise ValueError("model artifact checksum mismatch")
        return read_artifact(json.loads(payload))

    def _from_row(self, row: sqlite3.Row, generation: int) -> ModelSnapshot:
        return self._validate(self._read_model(row), row["feature_version"], generation)

    @staticmethod
    def _validate(model: TrainedModel, version: int, generation: int) -> ModelSnapshot:
        width = feature_dimensions(version)
        if model.feature_dimensions != width:
            raise ValueError("model feature width does not match its protocol version")
        if not 0 <= model.thresholds.legit_like < model.thresholds.cheat_like <= 1:
            raise ValueError("invalid model thresholds")
        kind = model.artifact.get("kind")
        if kind == ADDITIVE_SHAPE_KIND and version != 2:
            raise ValueError("additive shape artifacts require rotation-kinematics-v2")
        if kind == "logistic":
            weights = model.artifact["weights"]
            if len(weights) != width or not all(math.isfinite(value) for value in (*weights, model.artifact["bias"])):
                raise ValueError("invalid logistic coefficients")
        try:
            scorer = predictor_from_artifact(model.artifact)
            scores = [scorer.score([value] * width) for value in (0.0, 0.5)]
        except Exception as error:
            raise ValueError("model artifact could not be scored") from error
        if not all(0 <= score <= 1 for score in scores):
            raise ValueError("model produced an invalid score")
        return ModelSnapshot(Model(model.model_id, model.dataset_id, model.thresholds, width), scorer, generation)


def read_artifact(payload: dict) -> TrainedModel:
    for field_name in ("model_id", "dataset_id", "trainer"):
        if not isinstance(payload[field_name], str) or not payload[field_name].strip():
            raise ValueError(f"invalid model artifact field {field_name}")
    if type(payload["feature_dimensions"]) is not int:
        raise ValueError("invalid feature dimensions")
    calibration_id = payload.get("calibration_id")
    if calibration_id is not None and not isinstance(calibration_id, str):
        raise ValueError("invalid calibration dataset ID")
    return TrainedModel(
        model_id=payload["model_id"],
        dataset_id=payload["dataset_id"],
        trainer_name=payload["trainer"],
        thresholds=Thresholds.model_validate(payload["thresholds"]),
        artifact=payload["artifact"],
        feature_dimensions=payload["feature_dimensions"],
        calibration_id=calibration_id,
    )
