"""The scheduled cycle: purge, judge, retrain, publish.

One pass, in that order, and the order is the design:

1. **Purge** expired samples first, so training never sees data the retention policy has already promised to
   forget.
2. **Judge** the model that is currently answering. If it is misbehaving, take it back and *stop* — a cycle
   that rolled back and then immediately published something new would have undone its own rollback.
3. **Retrain** only when the dataset has actually changed. The dataset id is content-derived, so this is a
   string comparison, not a heuristic: unchanged data means retraining would produce a byte-identical model
   with the same id, and publishing it again would only churn the history.

The cycle is driven by an explicit call rather than an internal timer, so a test can run a hundred cycles
without waiting a hundred minutes.
"""

from __future__ import annotations

from dataclasses import dataclass, field
import logging
from threading import Lock

from app.dataset import build_dataset
from app.deployments import Deployments
from app.metrics import Metrics
from app.model import ModelSnapshot
from app.publish import HealthPolicy, ModelPublisher, should_rollback
from app.store import SampleStore
from app.train import Trainer, TrainedModel, train_model
from app.training_worker import TrainingWorker

logger = logging.getLogger(__name__)

@dataclass
class CycleOutcome:
    """What one pass did, in enough detail to log and to assert on."""

    purged: int = 0
    published: TrainedModel | None = None
    rolled_back: str | None = None
    rollback_reason: str | None = None
    skipped: str | None = None
    datasets_considered: int = 0
    staged: list[dict] = field(default_factory=list)

    @property
    def did_anything(self) -> bool:
        return bool(self.staged) or self.published is not None or self.rolled_back is not None or self.purged > 0


@dataclass
class OpsCycle:
    store: SampleStore
    publisher: ModelPublisher
    trainer: Trainer
    metrics: Metrics
    policy: HealthPolicy = field(default_factory=HealthPolicy)
    #: Called with the new model whenever the published pointer moves, so serving follows publication.
    on_model_changed: object = None
    deployments: Deployments | None = None
    v2_trainer: Trainer | None = None
    training_worker: TrainingWorker | None = None
    _job: Lock = field(default_factory=Lock, init=False, repr=False)

    def rollback_now(self) -> TrainedModel | None:
        """Roll back on demand, from the console rather than from a health check.

        Shares the same path as the automatic rollback so the two can never disagree about what a rollback
        means — the operator's button and the health check do exactly the same thing.
        """
        outcome = self._roll_back(CycleOutcome(), "manual rollback from the console")
        if outcome.rolled_back is None:
            return None
        return self.publisher.current()

    def run_once(self, tenants: list[str]) -> CycleOutcome:
        if not self._job.acquire(blocking=False):
            return CycleOutcome(skipped="training already running")
        try:
            return self._run(tenants)
        finally:
            self.metrics.queue_backlog = 0
            self._job.release()

    def _run(self, tenants: list[str]) -> CycleOutcome:
        outcome = CycleOutcome()

        outcome.purged = self.store.purge_expired()
        if self.deployments is not None:
            return self._stage(outcome, tenants)

        reason = should_rollback(self.metrics, self.policy)
        if reason is not None:
            return self._roll_back(outcome, reason)

        outcome.datasets_considered = len(tenants)
        return self._retrain(outcome, tenants)

    def _stage(self, outcome: CycleOutcome, tenants: list[str]) -> CycleOutcome:
        deployments = self.deployments
        outcome.datasets_considered = len(tenants)
        for (tenant, version), active in deployments.active().items():
            if tenant not in tenants:
                continue
            requests, errors, verdicts = self.metrics.deployment_health(tenant, version, active.generation)
            verdict_count = sum(verdicts.values())
            reason = None
            if requests >= 20 and errors / requests > self.policy.max_error_rate:
                reason = "inference errors"
            elif verdict_count >= self.policy.min_verdicts_before_judging:
                if verdicts["cheat_like"] / verdict_count > self.policy.max_cheat_ratio:
                    reason = "cheat-like verdict share"
                elif verdicts["uncertain"] / verdict_count > 0.99:
                    reason = "uncertain verdict share"
            if reason and deployments.rollback(tenant, version, reason, active.generation):
                self.metrics.record_rollback()
                outcome.rolled_back = active.model.model_id
                outcome.rollback_reason = reason

        for tenant in tenants:
            for version in (1, 2):
                try:
                    trainer = (self.v2_trainer or self.trainer) if version == 2 else self.trainer
                    candidate = self._stage_candidate(tenant, version, trainer)
                    if candidate is None:
                        continue
                    outcome.staged.append({"tenant_id": tenant, "feature_version": version,
                                           "model_id": candidate.model.model_id})
                except Exception:
                    self.metrics.record_training_error()
                    logger.exception("training failed for %s protocol %s", tenant, version)
        if not outcome.staged:
            outcome.skipped = "no new trainable dataset"
        return outcome

    def _stage_candidate(self, tenant: str, version: int, trainer: Trainer) -> ModelSnapshot | None:
        assert self.deployments is not None
        if self.training_worker is not None:
            revision = self.deployments.pending_training_revision(tenant, version, trainer.name)
            if revision is None:
                return None
            counts = self.store.labelled_counts(tenant, version)
            if len(counts) < 2:
                return self.deployments.finish_training(tenant, version, trainer.name, revision, None)
            self.metrics.queue_backlog = sum(counts.values())
            snapshot = self.training_worker.fit(tenant, version, trainer)
            return self.deployments.finish_training(tenant, version, trainer.name, snapshot.revision, snapshot.model)

        dataset = build_dataset(self.store, tenant, version)
        if not dataset.is_trainable() or self.deployments.seen_dataset(tenant, version, dataset.dataset_id, trainer.name):
            return None
        self.metrics.queue_backlog = len(dataset.samples)
        return self.deployments.stage(tenant, version, train_model(dataset, trainer))

    def _roll_back(self, outcome: CycleOutcome, reason: str) -> CycleOutcome:
        current = self.publisher.current()
        restored = self.publisher.rollback()

        if restored is None:
            # Nothing to go back to. Leaving the bad model in place is still better than having none: an
            # imperfect model that answers beats a service that stops answering.
            outcome.skipped = f"wanted to roll back ({reason}) but no earlier model is retained"
            return outcome

        outcome.rolled_back = current.model_id if current is not None else "unknown"
        outcome.rollback_reason = reason

        self.metrics.record_rollback()
        self.metrics.record_publish(restored.model_id, restored.dataset_id)
        self._notify(restored)
        return outcome

    def _retrain(self, outcome: CycleOutcome, tenants: list[str]) -> CycleOutcome:
        current = self.publisher.current()

        for tenant in tenants:
            dataset = build_dataset(self.store, tenant)
            if not dataset.is_trainable():
                outcome.skipped = "no dataset with both classes yet"
                continue

            if current is not None and dataset.dataset_id == current.dataset_id:
                outcome.skipped = "dataset unchanged since the published model"
                self.metrics.queue_backlog = 0
                continue

            # Everything in this dataset is about to be trained on, so it is no longer backlog.
            self.metrics.queue_backlog = len(dataset.samples)

            model = train_model(dataset, self.trainer)
            self.publisher.publish(model)
            self.metrics.queue_backlog = 0
            self.metrics.record_publish(model.model_id, model.dataset_id)
            self._notify(model)
            outcome.published = model
            return outcome

        if outcome.skipped is None:
            outcome.skipped = "no trainable dataset"
        return outcome

    def _notify(self, model: TrainedModel) -> None:
        if callable(self.on_model_changed):
            self.on_model_changed(model)
