"""Publish immutable model versions and roll back when exported health metrics cross their limits.

Publishing appends to the version history. Rollback retires the current version and restores the previous
one, keeping the model history available for inspection.
"""

from __future__ import annotations

from dataclasses import dataclass, field

from app.metrics import Metrics
from app.train import TrainedModel


@dataclass(frozen=True)
class HealthPolicy:
    """When a published model has to be taken back.

    The limits are conservative because rollback removes the new model from service for every tenant.
    """

    max_error_rate: float = 0.25
    max_cheat_ratio: float = 0.9
    min_verdicts_before_judging: int = 20


@dataclass
class PublishRecord:
    model: TrainedModel
    rolled_back: bool = False


@dataclass
class ModelPublisher:
    """The published model history, newest last, with at least two versions retained."""

    history: list[PublishRecord] = field(default_factory=list)

    def publish(self, model: TrainedModel) -> PublishRecord:
        record = PublishRecord(model=model)
        self.history.append(record)
        return record

    def current(self) -> TrainedModel | None:
        for record in reversed(self.history):
            if not record.rolled_back:
                return record.model
        return None

    def previous(self) -> TrainedModel | None:
        live = [record for record in self.history if not record.rolled_back]
        return live[-2].model if len(live) >= 2 else None

    def retained_versions(self) -> int:
        """How many models can still answer. Must stay at or above two to make rollback meaningful."""
        return len([record for record in self.history if not record.rolled_back])

    def rollback(self) -> TrainedModel | None:
        """Retire the newest live model and hand back the one before it.

        Returns ``None`` when there is nothing to roll back to, in which case the pointer is untouched: a
        rollback that lands on no model would take detection offline, which is worse than a bad model.
        """
        live = [record for record in self.history if not record.rolled_back]
        if len(live) < 2:
            return None

        live[-1].rolled_back = True
        return live[-2].model


def should_rollback(metrics: Metrics, policy: HealthPolicy) -> str | None:
    """The reason this model should be taken back, or ``None`` when it is behaving.

    Returns a human-readable reason for logging alongside the ``model_id`` that was rolled back.
    """
    if metrics.total_verdicts < policy.min_verdicts_before_judging:
        return None

    if metrics.error_rate > policy.max_error_rate:
        return f"error rate {metrics.error_rate:.3f} above {policy.max_error_rate}"

    cheat_ratio = metrics.cheat_ratio()
    if cheat_ratio > policy.max_cheat_ratio:
        return f"cheat-like ratio {cheat_ratio:.3f} above {policy.max_cheat_ratio}"

    return None
