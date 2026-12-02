import os
import sqlite3
from concurrent.futures import ThreadPoolExecutor
from concurrent.futures.process import BrokenProcessPool
from contextlib import closing
from datetime import datetime, timedelta, timezone
from threading import Barrier
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.dataset import LabelledSample, build_dataset, make_dataset
from app.deployments import Deployments
from app.main import create_app
from app.model import Model, ModelSnapshot, classify
from app.quota import QuotaLimiter
from app.serve import build_service
from app.schemas import InferenceResponseV2, Thresholds, Verdict
from app.store import SampleStore, read_training_revision
from app.train import LogisticTrainer, MotionTrainer, artifact_bytes, train_model


def model(width, offset=0):
    dataset = make_dataset([
        LabelledSample("normal", "one", (-1.0 + offset,) * width, "legit"),
        LabelledSample("suspect", "two", (1.0,) * width, "cheat"),
    ])
    return train_model(dataset, LogisticTrainer())


def request_headers(key):
    return {"authorization": f"Bearer {key}", "x-server-id": "server"}


def test_v2_response_bytes_match_schema_serialization_at_wire_boundaries():
    class FixtureScorer:
        def score(self, row):
            return row[0]

    thresholds = Thresholds(cheat_like=0.75, legit_like=0.0)
    snapshot = ModelSnapshot(Model("m-wire", "ds-wire", thresholds, 34), FixtureScorer(), 7)
    app = create_app(registry=SimpleNamespace(snapshot=lambda *_: snapshot))
    scores = [-0.0, 5e-324, 1e-7, 0.75, 1.0]
    sample_ids = ["样本", "subnormal", "scientific", "equal", "upper"]
    samples = [{"sample_id": key, "player_name": "test", "features": [score, *([0.0] * 33)]}
               for key, score in zip(sample_ids, scores, strict=True)]
    with TestClient(app) as client:
        response = client.post("/v2/inference", json={
            "contract_version": 2, "feature_schema": "rotation-kinematics-v2", "samples": samples,
        })
        schema = client.get("/openapi.json").json()

    expected = InferenceResponseV2(
        contract_version=2, model_id="m-wire", deployment_generation=7,
        verdicts=[Verdict(sample_id=key, score=score, verdict=classify(score, thresholds))
                  for key, score in zip(sample_ids, scores, strict=True)],
    ).model_dump_json().encode("utf-8")
    assert response.status_code == 200
    assert response.content == expected
    assert response.headers["content-type"] == "application/json"
    assert int(response.headers["content-length"]) == len(expected)
    success = schema["paths"]["/v2/inference"]["post"]["responses"]["200"]
    assert success["content"]["application/json"]["schema"]["$ref"] == "#/components/schemas/InferenceResponseV2"


def test_parallel_quota_reservations_cannot_overspend():
    limiter = QuotaLimiter(10)
    barrier = Barrier(2)

    def spend():
        barrier.wait()
        return limiter.try_consume("tenant", 6, now=0)

    with ThreadPoolExecutor(2) as pool:
        results = [pool.submit(spend) for _ in range(2)]
        assert sorted(result.result() for result in results) == [False, True]
    assert limiter.used("tenant", now=0) == 6


def test_authentication_is_consistent_across_shared_connection_threads(tmp_path):
    service = build_service(Settings(database_path=str(tmp_path / "auth.db"), retrain_interval_seconds=0))
    try:
        _, key = service.tenants.create("tenant", servers=["server"])
        with ThreadPoolExecutor(4) as pool:
            assert set(pool.map(lambda _: service.tenants.authenticate(key, "server"), range(400))) == {"tenant"}
        assert service.tenants.get("tenant").last_used_at is not None
        _, updated = service.tenants.rotate("tenant")
        assert service.tenants.authenticate(key, "server") is None
        assert service.tenants.authenticate(updated, "server") == "tenant"
    finally:
        service.close()


def test_file_snapshot_reader_does_not_block_a_tenant_authentication_write(tmp_path):
    database = str(tmp_path / "concurrent.db")
    service = build_service(Settings(database_path=database, retrain_interval_seconds=0))
    try:
        _, key = service.tenants.create("tenant", servers=["server"])
        with ThreadPoolExecutor(max_workers=1) as executor, closing(sqlite3.connect(database)) as reader:
            assert reader.execute("PRAGMA journal_mode").fetchone()[0] == "wal"
            reader.execute("BEGIN")
            reader.execute("SELECT COUNT(*) FROM samples").fetchone()
            assert executor.submit(service.tenants.authenticate, key, "server").result(timeout=2) == "tenant"
            assert service.tenants.get("tenant").last_used_at is not None
    finally:
        service.close()


def test_conflicting_recording_keeps_original_label_and_rows():
    service = build_service(Settings(database_path=":memory:"))
    try:
        _, key = service.tenants.create("tenant", servers=["server"])
        client = TestClient(service.app)
        body = {"contract_version": 1, "recording_session_id": "session", "label": "legit",
                "samples": [{"sample_id": "a", "player_name": "one", "features": [0.0] * 22}]}
        first = client.post("/v1/samples", json=body, headers=request_headers(key))
        repeated = client.post("/v1/samples", json=body, headers=request_headers(key))
        body["label"] = "cheat"
        body["samples"][0]["sample_id"] = "b"
        conflict = client.post("/v1/samples", json=body, headers=request_headers(key))

        assert first.json()["accepted"] == 1
        assert repeated.json()["rejected"] == 1
        assert conflict.status_code == 422
        assert conflict.json()["error"] == "invalid_request"
        assert service.store.session_label("tenant", "session") == "legit"
        assert service.store.sample_count() == 1
    finally:
        service.close()


@pytest.mark.parametrize("file_backed", [False, True])
def test_periodic_v2_training_stages_motion_model_and_keeps_current_release(tmp_path, file_backed):
    database = str(tmp_path / "recordings & models.db") if file_backed else ":memory:"
    service = build_service(Settings(database_path=database))
    try:
        _, key = service.tenants.create("tenant", servers=["server"])
        original = model(34)
        service.registry.stage("tenant", 2, original)
        active = service.registry.promote("tenant", 2, original.model_id, "control release")
        for label, direction in (("legit", -1.0), ("cheat", 1.0)):
            sample = {"sample_id": label, "player_name": label, "features": [direction] * 34}
            service.store.record("tenant", "server", label, label, [sample], feature_version=2)

        expected = train_model(build_dataset(service.store, "tenant", 2), MotionTrainer())
        service.ops.run_once()

        candidates = service.registry.history("tenant", 2)
        assert candidates[0]["trainer"] == "motion-logistic-v1"
        assert candidates[0]["model_id"] == expected.model_id
        assert service.registry.snapshot("tenant", 2).generation == active.generation
        client = TestClient(service.app)
        response = client.post("/v2/inference?shadow=true", json={
            "contract_version": 2, "feature_schema": "rotation-kinematics-v2",
            "samples": [{"sample_id": "s", "player_name": "fixture", "features": [0.0] * 34}],
        }, headers=request_headers(key))
        assert response.status_code == 200
        assert response.json()["model_id"] == candidates[0]["model_id"]
        service.ops.run_once()
        assert service.registry.history("tenant", 2) == candidates
        assert service.metrics.training_errors == 0
    finally:
        service.close()

    if file_backed:
        restarted = build_service(Settings(database_path=database))
        try:
            restarted.ops.run_once()
            assert restarted.training_worker._executor is None
            assert restarted.registry.history("tenant", 2) == candidates
        finally:
            restarted.close()


def test_training_revision_follows_committed_scope_changes_and_ignores_duplicates(tmp_path):
    database = str(tmp_path / "revision.db")
    store = SampleStore(database, wal=True)
    old = datetime.now(timezone.utc) - timedelta(days=91)
    sample = {"sample_id": "original", "player_name": "one", "features": [0.0] * 34}
    try:
        with closing(sqlite3.connect(database)) as observer:
            def revision(version=2, tenant="tenant"):
                return read_training_revision(observer, tenant, version)

            assert revision() == 0
            store.record("tenant", "local", "session", "legit", [sample], feature_version=2)
            inserted = revision()
            assert inserted > 0
            assert store.record("tenant", "local", "session", "legit", [sample], feature_version=2) == (0, 1)
            assert revision() == inserted

            extras = [dict(sample, sample_id=f"append-{index}", player_name="extra") for index in range(2)]
            store.record("tenant", "local", "session", "legit", extras, feature_version=2)
            appended = revision()
            assert appended == inserted + 1
            assert revision(1) == revision(2, "other") == 0

            observer.execute("BEGIN")
            observer.execute("UPDATE recording_sessions SET label = 'cheat' WHERE session_id = 'session'")
            assert revision() > appended
            observer.rollback()
            assert revision() == appended

            assert store.delete_player("tenant", "extra") == 2
            deleted = revision()
            assert deleted > appended
            assert store.undo_upload("tenant", "session") == 1
            undone = revision()
            assert undone > deleted
            assert store.undo_upload("tenant", "session") == 0
            assert revision() == undone

            store.record("tenant", "local", "expired", "legit", [sample], now=old, feature_version=1)
            expired_revision = revision(1)
            assert store.purge_expired() == 1
            assert revision(1) > expired_revision
            assert revision() == undone
    finally:
        store.close()


def test_a_write_during_fitting_does_not_mark_the_new_snapshot_as_inspected(tmp_path, monkeypatch):
    service = build_service(Settings(database_path=str(tmp_path / "snapshot.db")))
    try:
        service.tenants.create("tenant", servers=["server"])
        for label, direction in (("legit", -1.0), ("cheat", 1.0)):
            sample = {"sample_id": label, "player_name": label, "features": [direction] * 34}
            service.store.record("tenant", "server", label, label, [sample], feature_version=2)
        model_before_append = train_model(build_dataset(service.store, "tenant", 2), MotionTrainer())
        fit = service.training_worker.fit

        def fit_then_append(*args):
            result = fit(*args)
            sample = {"sample_id": "late", "player_name": "legit", "features": [0.0] * 34}
            service.store.record("tenant", "server", "legit", "legit", [sample], feature_version=2)
            return result

        with monkeypatch.context() as during_fit:
            during_fit.setattr(service.training_worker, "fit", fit_then_append)
            service.ops.run_once()
        assert service.registry.snapshot("tenant", 2, True).model.model_id == model_before_append.model_id
        assert service.registry.pending_training_revision("tenant", 2, "motion-logistic-v1") is not None

        service.ops.run_once()
        current = service.registry.snapshot("tenant", 2, True).model
        assert current.dataset_id == build_dataset(service.store, "tenant", 2).dataset_id
        assert current.model_id != model_before_append.model_id
        assert service.registry.pending_training_revision("tenant", 2, "motion-logistic-v1") is None
    finally:
        service.close()


def test_failed_staging_rolls_back_the_training_checkpoint(tmp_path, monkeypatch):
    service = build_service(Settings(database_path=str(tmp_path / "atomic.db")))
    try:
        candidate = model(34)
        trainer = candidate.trainer_name
        revision = service.registry.pending_training_revision("tenant", 2, trainer)
        assert revision is not None

        def fail_write(*args):
            raise sqlite3.OperationalError("test write failure")

        with monkeypatch.context() as failing_write:
            failing_write.setattr(service.registry, "_add", fail_write)
            with pytest.raises(sqlite3.OperationalError, match="test write failure"):
                service.registry.finish_training("tenant", 2, trainer, revision, candidate)

        assert service.registry.pending_training_revision("tenant", 2, trainer) == revision
        assert service.registry.snapshot("tenant", 2, True) is None
        assert service.registry.finish_training("tenant", 2, trainer, revision, candidate) is not None
        assert service.registry.pending_training_revision("tenant", 2, trainer) is None
        assert service.registry.pending_training_revision("tenant", 2, "lightgbm-v1") == revision
    finally:
        service.close()


def test_an_existing_model_can_checkpoint_a_legacy_dataset_at_revision_zero(tmp_path, monkeypatch):
    database = str(tmp_path / "legacy.db")
    with monkeypatch.context() as legacy_schema:
        legacy_schema.setattr("app.store._TRAINING_REVISIONS", "")
        with closing(SampleStore(database)) as store, closing(Deployments(database)) as deployments:
            for label, direction in (("legit", -1.0), ("cheat", 1.0)):
                sample = {"sample_id": label, "player_name": label, "features": [direction] * 34}
                store.record("tenant", "local", label, label, [sample], feature_version=2)
            trained = train_model(build_dataset(store, "tenant", 2), MotionTrainer())
            deployments.stage("tenant", 2, trained)

    service = build_service(Settings(database_path=database))
    try:
        service.tenants.create("tenant", servers=["local"])
        assert service.registry.pending_training_revision("tenant", 2, trained.trainer_name) == 0
        service.ops.run_once()
        assert service.registry.pending_training_revision("tenant", 2, trained.trainer_name) is None
        assert [entry["model_id"] for entry in service.registry.history("tenant", 2)] == [trained.model_id]
        assert service.metrics.training_errors == 0
    finally:
        service.close()


def test_a_failed_training_process_is_replaced_without_losing_the_release(tmp_path):
    service = build_service(Settings(database_path=str(tmp_path / "worker.db")))
    try:
        service.tenants.create("tenant", servers=["server"])
        active = model(34)
        service.registry.stage("tenant", 2, active)
        service.registry.promote("tenant", 2, active.model_id, "control release")
        for label, direction in (("legit", -1.0), ("cheat", 1.0)):
            sample = {"sample_id": label, "player_name": label, "features": [direction] * 34}
            service.store.record("tenant", "server", label, label, [sample], feature_version=2)
        service.ops.run_once()
        previous_candidate = service.registry.snapshot("tenant", 2, True).model.model_id
        with pytest.raises(BrokenProcessPool):
            service.training_worker._executor.submit(os._exit, 1).result(timeout=10)

        sample = {"sample_id": "new-normal", "player_name": "legit", "features": [0.0] * 34}
        service.store.record("tenant", "server", "legit", "legit", [sample], feature_version=2)
        service.ops.run_once()
        assert service.metrics.training_errors == 1
        assert service.registry.snapshot("tenant", 2, True).model.model_id == previous_candidate

        service.ops.run_once()
        assert service.registry.snapshot("tenant", 2, True).model.model_id != previous_candidate
        assert service.registry.snapshot("tenant", 2).model.model_id == active.model_id
    finally:
        service.close()


def test_additive_artifact_stages_and_restarts_in_v2_shadow(tmp_path):
    import json
    from dataclasses import replace
    from struct import pack

    from app.additive_shape import SHAPE_WIDTH, AdditiveShapePredictor
    from app.model import classify

    settings = Settings(database_path=str(tmp_path / "additive.db"), retrain_interval_seconds=0,
                        admin_password="local")
    predictor = AdditiveShapePredictor((0.0,) * SHAPE_WIDTH, -0.1, ((0, 0.1, 1.25),))
    active = model(34)
    candidate = replace(active, model_id="additive-shadow", artifact=predictor.artifact())
    samples = [[value] * 34 for value in (0.0, 0.2, 0.5)]
    inference = {"contract_version": 2, "feature_schema": "rotation-kinematics-v2",
                 "samples": [{"sample_id": str(index), "player_name": "one", "features": row}
                             for index, row in enumerate(samples)]}

    service = build_service(settings)
    try:
        _, key = service.tenants.create("first", servers=["server"])
        _, other = service.tenants.create("second", servers=["server"])
        headers = request_headers(key)
        client = TestClient(service.app)
        login = client.post("/admin/api/login", json={"username": settings.admin_username, "password": "local"})
        assert login.status_code == 200
        service.registry.stage("first", 2, active)
        service.registry.promote("first", 2, active.model_id, "fixture")
        before = client.post("/v2/inference", json=inference, headers=headers).json()
        endpoint = "/admin/api/models/candidate"
        artifact = json.loads(artifact_bytes(candidate))
        staged = client.post(endpoint, json={"tenant_id": "first", "feature_version": 2, "artifact": artifact})
        assert staged.status_code == 201
        wrong_width = {**artifact, "feature_dimensions": 22}
        rejected = client.post(endpoint, json={"tenant_id": "first", "feature_version": 1, "artifact": wrong_width})
        assert rejected.status_code == 422
        malformed = {**artifact, "artifact": {**candidate.artifact, "hinges": candidate.artifact["hinges"] * 2}}
        rejected = client.post(endpoint, json={"tenant_id": "first", "feature_version": 2, "artifact": malformed})
        assert rejected.status_code == 422
        shadow = client.post("/v2/inference?shadow=true", json=inference, headers=headers)
        assert shadow.status_code == 200
        assert shadow.json()["model_id"] == candidate.model_id
        assert client.get("/v2/model?shadow=true", headers=request_headers(other)).status_code == 404
        assert client.post("/v2/inference", json=inference, headers=headers).json() == before
        for row, result in zip(samples, shadow.json()["verdicts"], strict=True):
            expected = predictor.score(row)
            assert pack("!d", result["score"]) == pack("!d", expected)
            assert result["verdict"] == classify(expected, candidate.thresholds).value
    finally:
        service.close()

    restarted = build_service(settings)
    try:
        client = TestClient(restarted.app)
        assert client.post("/v2/inference?shadow=true", json=inference, headers=headers).json() == shadow.json()
        assert client.post("/v2/inference", json=inference, headers=headers).json() == before
    finally:
        restarted.close()


def test_candidate_release_rollback_and_restart_keep_scope(tmp_path):
    import json

    settings = Settings(database_path=str(tmp_path / "versions.db"), retrain_interval_seconds=0,
                        admin_password="local")
    service = build_service(settings)
    try:
        _, first_key = service.tenants.create("first", servers=["server"])
        _, second_key = service.tenants.create("second", servers=["server"])
        first_headers = request_headers(first_key)
        second_headers = request_headers(second_key)
        client = TestClient(service.app)
        client.post("/admin/api/login", json={"username": settings.admin_username, "password": "local"})
        original, replacement = model(34), model(34, offset=0.25)
        scope = {"tenant_id": "first", "feature_version": 2}
        assert service.ops is None
        for candidate in (original, replacement):
            staged = client.post("/admin/api/models/candidate", json={
                **scope, "artifact": json.loads(artifact_bytes(candidate)),
            })
            assert staged.status_code == 201
            if candidate is original:
                assert client.get("/v2/model", headers=first_headers).status_code == 404
                assert client.get("/v2/model?shadow=true", headers=first_headers).status_code == 200
            published = client.post("/admin/api/models/promote", json={**scope, "model_id": candidate.model_id})
            assert published.status_code == 200
        assert client.get("/v2/model", headers=second_headers).status_code == 404
        assert client.get("/v1/model", headers=first_headers).status_code == 404
        active = client.get("/v2/model", headers=first_headers).json()
        assert active["model_id"] == replacement.model_id
        inference = {"contract_version": 2, "feature_schema": "rotation-kinematics-v2",
                     "samples": [{"sample_id": "s", "player_name": "one", "features": [0.0] * 34}]}
        assert client.post("/v2/inference", json=inference, headers=first_headers).json()[
            "deployment_generation"
        ] == active["deployment_generation"]
        inference["samples"][0]["features"].pop()
        assert client.post("/v2/inference", json=inference, headers=first_headers).status_code == 422
        rolled_back = client.post("/admin/api/models/rollback", params=scope).json()
        assert rolled_back["restored"] == original.model_id
        assert rolled_back["deployment_generation"] > active["deployment_generation"]
        assert client.post("/admin/api/models/promote", json={
            "tenant_id": "second", "feature_version": 2, "model_id": original.model_id, "source_tenant": "first",
        }).status_code == 200
    finally:
        service.close()

    restarted = build_service(settings)
    try:
        client = TestClient(restarted.app)
        assert client.get("/v2/model", headers=first_headers).json()["deployment_generation"] == \
            rolled_back["deployment_generation"]
        assert client.get("/v2/model", headers=second_headers).json()["model_id"] == original.model_id
    finally:
        restarted.close()
