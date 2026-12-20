"""Represent the active model and map its scores to verdicts.

The scorer is kept alongside the model metadata so publication and rollback switch both together.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Protocol, Sequence

from app.schemas import FEATURE_DIMENSIONS, Thresholds, VerdictLabel


@dataclass(frozen=True)
class Model:
    """One published model version and the traceability chain behind it."""

    model_id: str
    dataset_id: str
    thresholds: Thresholds
    feature_dimensions: int = FEATURE_DIMENSIONS


class Scorer(Protocol):
    """Turns a feature vector into a cheat-direction score in ``[0, 1]``."""

    def score(self, features: Sequence[float]) -> float: ...


class StubScorer:
    """Always answers 0.0; used where a fixed verdict shape is needed without a real model."""

    def score(self, features: Sequence[float]) -> float:
        return 0.0


DEFAULT_MODEL = Model(
    model_id="m-0001",
    dataset_id="ds-0001",
    thresholds=Thresholds(cheat_like=0.7, legit_like=0.3),
)


class ModelRegistry:
    """The model currently in effect, or nothing on a fresh deployment.

    Publication and rollback replace the scorer together with the model metadata.
    """

    def __init__(self, model: Model | None = None, scorer: Scorer | None = None) -> None:
        self._model = model
        self._scorer = scorer

    @classmethod
    def with_default_model(cls) -> "ModelRegistry":
        return cls(DEFAULT_MODEL)

    @classmethod
    def cold_start(cls) -> "ModelRegistry":
        """A deployment that has never trained or published a model."""
        return cls(None)

    def current(self) -> Model | None:
        return self._model

    def scorer(self) -> Scorer:
        return self._scorer if self._scorer is not None else StubScorer()

    def set(self, model: Model, scorer: Scorer) -> None:
        self._model = model
        self._scorer = scorer

    def clear(self) -> None:
        self._model = None
        self._scorer = None


def classify(score: float, thresholds: Thresholds) -> VerdictLabel:
    """Map a score to a conclusion using the thresholds published with this model version."""
    if score >= thresholds.cheat_like:
        return VerdictLabel.CHEAT_LIKE
    if score <= thresholds.legit_like:
        return VerdictLabel.LEGIT_LIKE
    return VerdictLabel.UNCERTAIN
