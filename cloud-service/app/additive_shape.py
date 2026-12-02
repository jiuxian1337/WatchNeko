"""Score V2 rotation windows with an additive shape artifact."""

from __future__ import annotations

import math
from collections.abc import Sequence
from dataclasses import dataclass

from app.motion import shape_features
from app.schemas import V2_FEATURE_DIMENSIONS


ARTIFACT_KIND = "rotation-additive-shape-v1"
SHAPE_WIDTH = len(shape_features((0.0,) * V2_FEATURE_DIMENSIONS))


@dataclass(frozen=True)
class AdditiveShapePredictor:
    linear_weights: tuple[float, ...]
    bias: float
    hinges: tuple[tuple[int, float, float], ...]

    def score(self, features: Sequence[float]) -> float:
        return self._score_shape(shape_features(features))

    def _score_shape(self, shape: Sequence[float]) -> float:
        total = self.bias
        for value, weight in zip(shape, self.linear_weights):
            total += value * weight
        for index, knot, weight in self.hinges:
            value = shape[index]
            if value > knot:
                total += (value - knot) * weight
        return 1.0 / (1.0 + math.exp(-max(-60.0, min(60.0, total))))

    def score_batch(self, rows: Sequence[Sequence[float]]) -> list[float]:
        return [self.score(row) for row in rows]

    def artifact(self) -> dict:
        return {
            "kind": ARTIFACT_KIND,
            "linear_weights": list(self.linear_weights),
            "bias": self.bias,
            "hinges": [{"index": index, "knot": knot, "weight": weight} for index, knot, weight in self.hinges],
        }


def score_additive_members(predictors: Sequence[AdditiveShapePredictor], rows: Sequence[Sequence[float]]
                           ) -> list[list[float]]:
    """Score in member order, extracting each row's shape once."""
    scores: list[list[float]] = [[] for _ in predictors]
    if not scores:
        return scores
    for row in rows:
        shape = shape_features(row)
        for predictor, member_scores in zip(predictors, scores, strict=True):
            member_scores.append(predictor._score_shape(shape))
    return scores


def _coefficient(value: object, field: str) -> float:
    if type(value) not in (int, float):
        raise ValueError(f"additive shape {field} must be a finite number")
    try:
        coefficient = float(value)
    except OverflowError as error:
        raise ValueError(f"additive shape {field} must be a finite number") from error
    if not math.isfinite(coefficient):
        raise ValueError(f"additive shape {field} must be a finite number")
    return coefficient


def predictor_from_additive_shape_artifact(artifact: dict) -> AdditiveShapePredictor:
    if not isinstance(artifact, dict) or artifact.get("kind") != ARTIFACT_KIND:
        raise ValueError("invalid additive shape artifact kind")
    linear_weights = artifact.get("linear_weights")
    if not isinstance(linear_weights, (list, tuple)) or len(linear_weights) != SHAPE_WIDTH:
        raise ValueError(f"additive shape requires {SHAPE_WIDTH} linear coefficients")
    weights = tuple(_coefficient(value, "linear coefficient") for value in linear_weights)
    bias = _coefficient(artifact.get("bias"), "bias")

    terms = artifact.get("hinges")
    if not isinstance(terms, (list, tuple)) or len(terms) > SHAPE_WIDTH:
        raise ValueError("invalid additive shape hinges")
    hinges = []
    indices = set()
    for term in terms:
        if not isinstance(term, dict):
            raise ValueError("invalid additive shape hinge")
        index = term.get("index")
        if type(index) is not int or not 0 <= index < SHAPE_WIDTH or index in indices:
            raise ValueError("invalid additive shape hinge index")
        knot = _coefficient(term.get("knot"), "hinge knot")
        weight = _coefficient(term.get("weight"), "hinge weight")
        indices.add(index)
        hinges.append((index, knot, weight))
    return AdditiveShapePredictor(weights, bias, tuple(hinges))
