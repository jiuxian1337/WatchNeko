"""Compact rotation features derived from the V2 wire vector."""

from __future__ import annotations

import math
from itertools import pairwise
from math import fsum
from statistics import median
from typing import Sequence

from app.schemas import V2_FEATURE_DIMENSIONS

# Two eight-value axis summaries precede the signed pitch mean and the log amplitudes.
SIGNED_PITCH_FEATURE_OFFSET = 16
AMPLITUDE_FEATURE_OFFSET = 17


def _axis_features(values: Sequence[float], steps: Sequence[float] | None = None) -> tuple[float, ...]:
    magnitudes = tuple(map(abs, values))
    if steps is None:
        steps = [abs(right - left) for left, right in pairwise(values)]
    reversals = sum([left * right < 0 for left, right in pairwise(values)])
    return (
        fsum(magnitudes[:5]) / 5,
        magnitudes[5],
        fsum(magnitudes[6:]) / 5,
        fsum(steps) / len(steps),
        max(steps),
        abs(fsum(values) / len(values)),
        reversals / len(steps),
        magnitudes.count(0.0) / len(magnitudes),
    )


def motion_features(row: Sequence[float], timing: bool = False) -> tuple[float, ...]:
    """Summarize a window while preserving the order around the attack."""
    if len(row) != V2_FEATURE_DIMENSIONS:
        raise ValueError("motion features require a 34-value V2 window")
    # The axes on the wire have already been individually normalized. Keep absolute amplitude
    # separately. Horizontal reflection leaves the summary unchanged, while signed pitch is retained.
    yaw = row[:22:2]
    pitch = row[1:22:2]
    return _motion_summary(row, fsum(pitch) / len(pitch), _axis_features(yaw), _axis_features(pitch), timing)


def _motion_summary(row: Sequence[float], signed_pitch: float, yaw_summary: tuple[float, ...],
                    pitch_summary: tuple[float, ...], timing: bool) -> tuple[float, ...]:
    shape = (
        *yaw_summary,
        *pitch_summary,
        signed_pitch,
        math.log1p(abs(row[22])),
        math.log1p(abs(row[23])),
    )
    if not timing:
        return shape
    gaps = [max(0.0, value) for value in row[24:]]
    typical_gap = median(gaps)
    return (*shape, math.log1p(typical_gap), math.log1p(median(abs(gap - typical_gap) for gap in gaps)))


def _phase_means(magnitudes: Sequence[float]) -> tuple[float, ...]:
    # The middle region contains the filter positions closest to the attack anchor.
    middle = magnitudes[3:-3]
    return fsum(magnitudes[:3]) / 3, fsum(middle) / len(middle), fsum(magnitudes[-3:]) / 3


def temporal_motion_features(row: Sequence[float], timing: bool = False) -> tuple[float, ...]:
    """Add phase-local first and second differences without depending on horizontal direction."""
    if len(row) != V2_FEATURE_DIMENSIONS:
        raise ValueError("motion features require a 34-value V2 window")
    yaw, pitch = row[:22:2], row[1:22:2]
    yaw_summary, yaw_phases = _temporal_axis(yaw)
    pitch_summary, pitch_phases = _temporal_axis(pitch)
    shape = _motion_summary(row, fsum(pitch) / len(pitch), yaw_summary, pitch_summary, timing)
    return (*shape, *yaw_phases, *pitch_phases)


def shape_features(row: Sequence[float]) -> tuple[float, ...]:
    """Extract the temporal shape summary used by the additive estimator."""
    if len(row) != V2_FEATURE_DIMENSIONS:
        raise ValueError("motion features require a 34-value V2 window")
    yaw_summary, yaw_phases = _temporal_axis(row[:22:2])
    pitch_summary, pitch_phases = _temporal_axis(row[1:22:2])
    return (*yaw_summary, *pitch_summary, *yaw_phases, *pitch_phases)


def _temporal_axis(values: Sequence[float]) -> tuple[tuple[float, ...], tuple[float, ...]]:
    differences = [right - left for left, right in pairwise(values)]
    steps = [abs(difference) for difference in differences]
    curvature = [abs(right - left) for left, right in pairwise(differences)]
    return _axis_features(values, steps), (*_phase_means(steps), *_phase_means(curvature))
