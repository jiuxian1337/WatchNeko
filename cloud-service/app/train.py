"""Training: turn a dataset into a model artifact plus the metadata that makes it traceable.

The gradient-boosted tree is one *backend* here, not the architecture. A `Trainer` is anything that can fit a
feature matrix and score a vector, which keeps the pipeline testable without a native library and lets the
backend be swapped without touching dataset versioning, threshold derivation or publication.

Two properties are load-bearing and both are tested:

* **Determinism.** The same dataset and the same trainer produce the same ``model_id``. That is what makes
  "which data trained this model" answerable by construction rather than by bookkeeping.
* **Thresholds travel with the model.** They are derived from this model's own score distribution, so a
  published model can never be paired with thresholds tuned for a different one.
"""

from __future__ import annotations

import hashlib
import json
import math
from collections import Counter
from dataclasses import dataclass, replace
from statistics import fmean, pstdev
from threading import Lock
from typing import Protocol, Sequence

from app.additive_shape import ARTIFACT_KIND as ADDITIVE_SHAPE_KIND, predictor_from_additive_shape_artifact
from app.dataset import CHEAT, Dataset
from app.model import score_batch
from app.motion import AMPLITUDE_FEATURE_OFFSET, SIGNED_PITCH_FEATURE_OFFSET, motion_features, shape_features, temporal_motion_features
from app.schemas import FEATURE_DIMENSIONS, Thresholds, V2_FEATURE_DIMENSIONS


class Trainer(Protocol):
    """Fits a feature matrix and scores a vector in ``[0, 1]``, cheat-direction."""

    @property
    def name(self) -> str: ...

    def fit(self, features: Sequence[Sequence[float]], labels: Sequence[int]) -> "Predictor": ...


class Predictor(Protocol):
    def score(self, features: Sequence[float]) -> float: ...

    def artifact(self) -> dict: ...


@dataclass(frozen=True)
class TrainedModel:
    model_id: str
    dataset_id: str
    trainer_name: str
    thresholds: Thresholds
    artifact: dict
    feature_dimensions: int
    calibration_id: str | None = None


class _LogisticPredictor:
    def __init__(self, weights: list[float], bias: float) -> None:
        self._weights = weights
        self._bias = bias

    def score(self, features: Sequence[float]) -> float:
        total = self._bias
        for weight, value in zip(self._weights, features):
            total += weight * value
        return 1.0 / (1.0 + math.exp(-max(-60.0, min(60.0, total))))

    def artifact(self) -> dict:
        return {"kind": "logistic", "weights": self._weights, "bias": self._bias}


class LogisticTrainer:
    """A dependency-free backend: plain batch gradient descent, fixed iteration count.

    Deterministic by construction (no shuffling, no random init), which is what the determinism requirement
    needs. It is a real model, not a stub — just a deliberately simple one.
    """

    def __init__(self, iterations: int = 400, learning_rate: float = 0.5, l2: float = 0.0) -> None:
        self._iterations = iterations
        self._learning_rate = learning_rate
        self._l2 = l2

    @property
    def name(self) -> str:
        return "logistic-v1"

    def fit(self, features: Sequence[Sequence[float]], labels: Sequence[int]) -> _LogisticPredictor:
        if not features:
            raise ValueError("cannot fit on an empty dataset")

        if len(features[0]) == V2_FEATURE_DIMENSIONS:
            return self.fit_scaled(features, labels)
        return self._fit(features, labels)

    def fit_scaled(self, features: Sequence[Sequence[float]], labels: Sequence[int],
                   importance: Sequence[float] | None = None, *,
                   feature_noise_variance: Sequence[float] | None = None) -> _LogisticPredictor:
        if not features:
            raise ValueError("cannot fit on an empty dataset")
        columns = list(zip(*features, strict=True))
        noise = feature_noise_variance if feature_noise_variance is not None else [0.0] * len(columns)
        if importance is None:
            centers = [fmean(column) for column in columns]
            scales = []
            for column, center, extra in zip(columns, centers, noise, strict=True):
                scale = pstdev(column, mu=center)
                scales.append(math.hypot(scale, math.sqrt(extra)) if extra else scale or 1.0)
        else:
            mass = math.fsum(importance)
            centers = [math.fsum(value * weight for value, weight in zip(column, importance, strict=True)) / mass
                       for column in columns]
            scales = []
            for column, center, extra in zip(columns, centers, noise, strict=True):
                variance = math.fsum(weight * (value - center) ** 2
                                     for value, weight in zip(column, importance, strict=True)) / mass
                variance += extra
                scales.append(math.sqrt(variance) if variance > 1e-12 else 1.0)
        normalized = [
            [(value - center) / scale for value, center, scale in zip(row, centers, scales, strict=True)]
            for row in features
        ]
        fitted = self._fit(normalized, labels, importance).artifact()
        weights = [weight / scale for weight, scale in zip(fitted["weights"], scales, strict=True)]
        bias = fitted["bias"] - sum(weight * center for weight, center in zip(weights, centers, strict=True))
        return _LogisticPredictor(weights, bias)

    def _fit(self, features: Sequence[Sequence[float]], labels: Sequence[int],
             importance: Sequence[float] | None = None) -> _LogisticPredictor:
        try:
            import numpy as np
        except ImportError:
            return self._fit_scalar(features, labels, importance)

        matrix = np.asarray(features, dtype=np.float64)
        target = np.asarray(labels, dtype=np.float64)
        weights = np.zeros(matrix.shape[1])
        bias = 0.0
        sample_weights = np.asarray(importance, dtype=np.float64) if importance is not None else None
        mass = len(matrix) if sample_weights is None else float(sample_weights.sum())
        for _ in range(self._iterations):
            linear = np.einsum("ij,j->i", matrix, weights) + bias
            error = 1.0 / (1.0 + np.exp(-np.clip(linear, -60, 60))) - target
            if sample_weights is not None:
                error *= sample_weights
            gradient = np.einsum("ij,i->j", matrix, error) / mass
            weights -= self._learning_rate * (gradient + self._l2 * weights)
            bias -= self._learning_rate * float(error.sum()) / mass
        return _LogisticPredictor(weights.tolist(), bias)

    def _fit_scalar(self, features: Sequence[Sequence[float]], labels: Sequence[int],
                    importance: Sequence[float] | None) -> _LogisticPredictor:
        dimensions = len(features[0])
        weights = [0.0] * dimensions
        bias = 0.0
        sample_weights = importance if importance is not None else [1.0] * len(features)
        mass = math.fsum(sample_weights)

        for _ in range(self._iterations):
            gradient = [0.0] * dimensions
            bias_gradient = 0.0
            for row, label, weight in zip(features, labels, sample_weights, strict=True):
                total = bias + sum(w * v for w, v in zip(weights, row))
                predicted = 1.0 / (1.0 + math.exp(-max(-60.0, min(60.0, total))))
                error = weight * (predicted - label)
                bias_gradient += error
                for index in range(dimensions):
                    gradient[index] += error * row[index]
            bias -= self._learning_rate * bias_gradient / mass
            for index in range(dimensions):
                weights[index] -= self._learning_rate * (gradient[index] / mass + self._l2 * weights[index])

        return _LogisticPredictor(weights, bias)


class _LightGBMPredictor:
    """Wraps a LightGBM booster. Reconstructible from its artifact, which is what makes it servable."""

    def __init__(self, booster) -> None:
        self._booster = booster
        self._lock = Lock()

    def score(self, features: Sequence[float]) -> float:
        return self.score_batch([features])[0]

    def score_batch(self, rows: Sequence[Sequence[float]]) -> list[float]:
        import numpy as np

        if not len(rows):
            return []
        with self._lock:
            return self._booster.predict(np.asarray(rows, dtype=np.float64), num_threads=1).tolist()

    def artifact(self) -> dict:
        return {"kind": "lightgbm", "model": self._booster.model_to_string()}


class LightGBMTrainer:
    """The production backend. Imported lazily so the service runs without the native library present.

    The settings are chosen for reproducibility rather than speed: a model whose ``model_id`` names its
    inputs must also be the model those inputs actually produce, so determinism is not optional here.
    """

    def __init__(self, regularized: bool = False) -> None:
        self._regularized = regularized

    @property
    def name(self) -> str:
        return "lightgbm-v1"

    def fit(self, features: Sequence[Sequence[float]], labels: Sequence[int]) -> _LightGBMPredictor:
        return self.fit_weighted(features, labels)

    def fit_weighted(self, features: Sequence[Sequence[float]], labels: Sequence[int],
                     importance: Sequence[float] | None = None) -> _LightGBMPredictor:
        import lightgbm  # noqa: PLC0415 - optional dependency, resolved at training time

        classifier = lightgbm.LGBMClassifier(
            n_estimators=60 if self._regularized else 120,
            num_leaves=7 if self._regularized else 15,
            max_depth=3 if self._regularized else -1,
            min_child_samples=10 if self._regularized else 5,
            min_child_weight=0.5 if self._regularized else 0.001,
            learning_rate=0.05 if self._regularized else 0.1,
            reg_lambda=2.0 if self._regularized else 0.0,
            deterministic=True,
            force_row_wise=True,
            random_state=0,
            n_jobs=1,
            verbose=-1,
        )
        classifier.fit(list(features), list(labels),
                       sample_weight=None if importance is None else list(importance))
        return _LightGBMPredictor(classifier.booster_)


class _MotionPredictor:
    def __init__(self, predictor: Predictor, timing: bool, temporal: bool = False) -> None:
        self._predictor = predictor
        self._timing = timing
        self._features = temporal_motion_features if temporal else motion_features
        self._kind = "rotation-temporal-v1" if temporal else "rotation-motion-v1"

    def score(self, features: Sequence[float]) -> float:
        return self._predictor.score(self._features(features, self._timing))

    def score_batch(self, rows: Sequence[Sequence[float]]) -> list[float]:
        return score_batch(self._predictor, [self._features(row, self._timing) for row in rows])

    def artifact(self) -> dict:
        return {"kind": self._kind, "timing": self._timing, "estimator": self._predictor.artifact()}


class _ShapeMotionPredictor(_MotionPredictor):
    """Score a temporal logistic artifact with the three zero-weight coordinates omitted."""

    def __init__(self, predictor: _LogisticPredictor) -> None:
        super().__init__(predictor, timing=False, temporal=True)
        weights = predictor._weights
        self._shape_head = _LogisticPredictor(
            weights[:SIGNED_PITCH_FEATURE_OFFSET] + weights[AMPLITUDE_FEATURE_OFFSET + 2:], predictor._bias,
        )

    def score(self, features: Sequence[float]) -> float:
        return self._shape_head.score(shape_features(features))

    def score_batch(self, rows: Sequence[Sequence[float]]) -> list[float]:
        score = self._shape_head.score
        return [score(shape_features(row)) for row in rows]


class WeightedLogisticTrainer(LogisticTrainer):
    """Regularized control that fits the original, ordered V2 inputs."""

    def __init__(self) -> None:
        super().__init__(learning_rate=0.1, l2=0.05)

    @property
    def name(self) -> str:
        return "weighted-logistic-v2"

    def fit_weighted(self, features: Sequence[Sequence[float]], labels: Sequence[int],
                     importance: Sequence[float] | None = None) -> _LogisticPredictor:
        return self.fit_scaled(features, labels, importance)


class MotionTrainer:
    """Fit a compact V2 model with equal total weight per player within each class."""

    def __init__(self, *, boosting: bool = False, timing: bool = False, temporal: bool = False) -> None:
        self._boosting = boosting
        self._timing = timing
        self._temporal = temporal

    @property
    def name(self) -> str:
        estimator = "lightgbm" if self._boosting else "logistic"
        representation = "temporal" if self._temporal else "motion"
        return f"{representation}-{'timed-' if self._timing else ''}{estimator}-v1"

    def fit(self, features: Sequence[Sequence[float]], labels: Sequence[int]) -> _MotionPredictor:
        return self.fit_weighted(features, labels)

    def fit_weighted(self, features: Sequence[Sequence[float]], labels: Sequence[int],
                     importance: Sequence[float] | None = None) -> _MotionPredictor:
        extract = temporal_motion_features if self._temporal else motion_features
        matrix = [extract(row, self._timing) for row in features]
        if self._boosting:
            predictor = LightGBMTrainer(regularized=True).fit_weighted(matrix, labels, importance)
        else:
            predictor = WeightedLogisticTrainer().fit_weighted(matrix, labels, importance)
        return _MotionPredictor(predictor, self._timing, self._temporal)


class TemporalShapeTrainer(MotionTrainer):
    """Fit temporal summaries independent of axis signs and stored rotation peaks."""

    def __init__(self) -> None:
        super().__init__(temporal=True)

    @property
    def name(self) -> str:
        return "temporal-shape-logistic-v1"

    def fit_weighted(self, features: Sequence[Sequence[float]], labels: Sequence[int],
                     importance: Sequence[float] | None = None) -> _MotionPredictor:
        # Leave the signed pitch mean and both log peaks at zero during fitting. The linear
        # coefficients for these inputs stay zero in the existing temporal scorer format.
        matrix = []
        for row in features:
            values = temporal_motion_features(row)
            matrix.append((*values[:SIGNED_PITCH_FEATURE_OFFSET], 0.0, 0.0, 0.0,
                           *values[AMPLITUDE_FEATURE_OFFSET + 2:]))
        predictor = WeightedLogisticTrainer().fit_weighted(matrix, labels, importance)
        return _MotionPredictor(predictor, timing=False, temporal=True)


class AmplitudeRegularizedTrainer(MotionTrainer):
    """Penalize amplitude-sensitive coefficients, optionally excluding the signed pitch mean."""

    def __init__(self, strength: float = 1.0, *, symmetric_pitch: bool = False) -> None:
        super().__init__(temporal=True)
        if not math.isfinite(strength) or strength < 0.0:
            raise ValueError("amplitude regularization strength must be finite and nonnegative")
        self._strength = strength
        self._symmetric_pitch = symmetric_pitch

    @property
    def name(self) -> str:
        symmetry = "symmetric-" if self._symmetric_pitch else ""
        return f"temporal-{symmetry}amplitude-regularized-{self._strength:g}-logistic-v1"

    def fit_weighted(self, features: Sequence[Sequence[float]], labels: Sequence[int],
                     importance: Sequence[float] | None = None) -> _MotionPredictor:
        summaries = map(temporal_motion_features, features)
        if self._symmetric_pitch:
            matrix = [(*row[:SIGNED_PITCH_FEATURE_OFFSET], 0.0, *row[AMPLITUDE_FEATURE_OFFSET:]) for row in summaries]
        else:
            matrix = list(summaries)
        if not matrix:
            raise ValueError("cannot fit on an empty dataset")
        weights = importance if importance is not None else [1.0] * len(features)
        total_weight = math.fsum(weights)
        noise = [0.0] * len(matrix[0])
        for axis in range(2):
            changes = []
            for row, weight in zip(features, weights, strict=True):
                amplitude = abs(row[FEATURE_DIMENSIONS + axis])
                proportion = amplitude / (1.0 + amplitude)
                smaller = math.log1p(-0.5 * proportion)
                larger = math.log1p(proportion)
                changes.append(weight * (smaller**2 + larger**2))
            # Each axis uses half and double gains twice each in a five-view stress set.
            noise[AMPLITUDE_FEATURE_OFFSET + axis] = self._strength * 0.4 * math.fsum(changes) / total_weight
        predictor = WeightedLogisticTrainer().fit_scaled(matrix, labels, importance, feature_noise_variance=noise)
        return _MotionPredictor(predictor, timing=False, temporal=True)


def player_weights(dataset: Dataset) -> list[float]:
    groups = [(sample.label, sample.player_name.casefold()) for sample in dataset.samples]
    counts = Counter(groups)
    players_per_class = Counter(label for label, _ in counts)
    class_mass = len(counts) / len(players_per_class)
    return [class_mass / (players_per_class[label] * counts[(label, player)]) for label, player in groups]


def available_trainers() -> dict[str, Trainer]:
    """Backends this deployment can actually use."""
    trainers: dict[str, Trainer] = {"logistic": LogisticTrainer()}
    try:
        import lightgbm  # noqa: F401, PLC0415

        trainers["lightgbm"] = LightGBMTrainer()
    except Exception:
        pass
    return trainers


def _model_id(dataset_id: str, trainer_name: str, artifact: dict,
              thresholds: Thresholds, calibration_id: str | None) -> str:
    payload = json.dumps([dataset_id, trainer_name, artifact, thresholds.model_dump(), calibration_id],
                         sort_keys=True, allow_nan=False)
    digest = hashlib.sha256(payload.encode("utf-8"))
    return "m-" + digest.hexdigest()[:16]


def derive_thresholds(predictor: Predictor, dataset: Dataset) -> Thresholds:
    """Pick thresholds from this model's own score distribution over its own training data.

    The cheat bound sits at the 20th percentile of cheat-labelled scores and the legit bound at the 80th
    percentile of legit-labelled scores, so each bound tolerates the model's own weakest fifth. If the two
    distributions overlap the bounds are pushed apart to keep ``legit_like < cheat_like``; the band between
    them is exactly the region the model declines to call.
    """
    scores = score_batch(predictor, [sample.features for sample in dataset.samples])
    cheat_scores, legit_scores = [], []
    for sample, score in zip(dataset.samples, scores, strict=True):
        (cheat_scores if sample.label == CHEAT else legit_scores).append(score)

    cheat_like = round(_percentile(sorted(cheat_scores), 0.2), 6)
    legit_like = round(_percentile(sorted(legit_scores), 0.8), 6)

    if legit_like >= cheat_like:
        middle = (legit_like + cheat_like) / 2.0
        cheat_like = min(1.0, middle + 0.01)
        legit_like = max(0.0, middle - 0.01)

    return Thresholds(cheat_like=round(cheat_like, 6), legit_like=round(legit_like, 6))


def _percentile(values: list[float], fraction: float) -> float:
    if not values:
        return 0.0
    index = min(len(values) - 1, max(0, int(round(fraction * (len(values) - 1)))))
    return values[index]


def train_model(dataset: Dataset, trainer: Trainer, calibration: Dataset | None = None) -> TrainedModel:
    """Fit a model for a dataset and package it with its thresholds."""
    if not dataset.is_trainable():
        raise ValueError(
            "dataset needs both cheat and legit samples; "
            f"got {dataset.cheat_count} cheat and {dataset.legit_count} legit"
        )

    features = [list(sample.features) for sample in dataset.samples]
    labels = [1 if sample.label == CHEAT else 0 for sample in dataset.samples]

    if isinstance(trainer, (MotionTrainer, WeightedLogisticTrainer)):
        predictor = trainer.fit_weighted(features, labels, player_weights(dataset))
    else:
        predictor = trainer.fit(features, labels)
    if calibration is not None and not calibration.is_trainable():
        raise ValueError("calibration needs both cheat and legit samples")
    thresholds = derive_thresholds(predictor, calibration or dataset)
    artifact = predictor.artifact()
    calibration_id = calibration.dataset_id if calibration is not None else None

    return TrainedModel(
        model_id=_model_id(dataset.dataset_id, trainer.name, artifact, thresholds, calibration_id),
        dataset_id=dataset.dataset_id,
        trainer_name=trainer.name,
        thresholds=thresholds,
        artifact=artifact,
        feature_dimensions=len(features[0]),
        calibration_id=calibration_id,
    )


def with_thresholds(model: TrainedModel, thresholds: Thresholds) -> TrainedModel:
    model_id = _model_id(model.dataset_id, model.trainer_name, model.artifact, thresholds, model.calibration_id)
    return replace(model, model_id=model_id, thresholds=thresholds)


def predictor_from_artifact(artifact: dict) -> Predictor:
    """Rebuild a scorer from a model artifact."""
    kind = artifact.get("kind")
    if kind == "logistic":
        return _LogisticPredictor(list(artifact["weights"]), float(artifact["bias"]))
    if kind == ADDITIVE_SHAPE_KIND:
        return predictor_from_additive_shape_artifact(artifact)
    if kind == "lightgbm":
        import lightgbm  # noqa: PLC0415 - only needed for this backend

        return _LightGBMPredictor(lightgbm.Booster(model_str=artifact["model"]))
    if kind in ("rotation-motion-v1", "rotation-temporal-v1"):
        temporal = kind == "rotation-temporal-v1"
        timing = artifact["timing"]
        estimator = artifact["estimator"]
        if not isinstance(timing, bool) or estimator.get("kind") not in ("logistic", "lightgbm"):
            raise ValueError("invalid motion artifact")
        if estimator["kind"] == "logistic":
            extract = temporal_motion_features if temporal else motion_features
            width = len(extract([0.0] * V2_FEATURE_DIMENSIONS, timing))
            weights = estimator["weights"]
            if len(weights) != width or not all(math.isfinite(value) for value in (*weights, estimator["bias"])):
                raise ValueError("invalid motion estimator coefficients")
        predictor = predictor_from_artifact(estimator)
        if (temporal and not timing and isinstance(predictor, _LogisticPredictor)
                and not any(predictor._weights[SIGNED_PITCH_FEATURE_OFFSET:AMPLITUDE_FEATURE_OFFSET + 2])):
            return _ShapeMotionPredictor(predictor)
        return _MotionPredictor(predictor, timing, temporal)
    raise ValueError(f"cannot rebuild a scorer from artifact kind {kind!r}")


def artifact_bytes(model: TrainedModel) -> bytes:
    """The model file, as it would be written to disk."""
    return json.dumps(
        {
            "model_id": model.model_id,
            "dataset_id": model.dataset_id,
            "trainer": model.trainer_name,
            "calibration_id": model.calibration_id,
            "feature_dimensions": model.feature_dimensions,
            "thresholds": {
                "cheat_like": model.thresholds.cheat_like,
                "legit_like": model.thresholds.legit_like,
            },
            "artifact": model.artifact,
        },
        indent=2,
        sort_keys=True,
        allow_nan=False,
    ).encode("utf-8")
