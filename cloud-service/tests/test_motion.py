import struct
from collections import Counter
from math import fsum, log1p
from random import Random
from statistics import fmean, median

import pytest

from app.dataset import LabelledSample, make_dataset
from app.motion import motion_features, shape_features, temporal_motion_features
from app.train import (
    AmplitudeRegularizedTrainer, MotionTrainer, TemporalShapeTrainer, _MotionPredictor, _ShapeMotionPredictor,
    player_weights, predictor_from_artifact, train_model,
)


def _reference_axis(values):
    magnitudes = tuple(map(abs, values))
    differences = [right - left for left, right in zip(values, values[1:])]
    steps = list(map(abs, differences))
    curvature = [abs(right - left) for left, right in zip(differences, differences[1:])]
    reversals = sum(left * right < 0 for left, right in zip(values, values[1:]))
    summary = (
        fsum(magnitudes[:5]) / 5, magnitudes[5], fsum(magnitudes[6:]) / 5,
        fsum(steps) / len(steps), max(steps), abs(fsum(values) / len(values)),
        reversals / len(steps), magnitudes.count(0.0) / len(magnitudes),
    )
    phases = tuple(
        value
        for sequence in (steps, curvature)
        for value in (fsum(sequence[:3]) / 3, fmean(sequence[3:-3]), fsum(sequence[-3:]) / 3)
    )
    return summary, phases


def _reference_features(row, timing):
    yaw, pitch = row[:22:2], row[1:22:2]
    yaw_summary, yaw_phases = _reference_axis(yaw)
    pitch_summary, pitch_phases = _reference_axis(pitch)
    summary = (*yaw_summary, *pitch_summary, fsum(pitch) / len(pitch),
               log1p(abs(row[22])), log1p(abs(row[23])))
    if timing:
        gaps = [max(0.0, value) for value in row[24:]]
        typical_gap = median(gaps)
        summary += (log1p(typical_gap), log1p(median(abs(gap - typical_gap) for gap in gaps)))
    return (*summary, *yaw_phases, *pitch_phases)


def _rotation(yaw: float, pitch: float, gap: float) -> tuple[float, ...]:
    steps = tuple(value for i in range(11) for value in (yaw * (i - 5) / 5, pitch * (5 - i) / 5))
    return (*steps, 2.0, 4.0, *((gap,) * 10))


def test_motion_model_is_horizontal_reflection_invariant_and_timing_is_explicit():
    original = _rotation(1, 1, 50)
    reflected = _rotation(-1, 1, 50)
    paced = _rotation(1, 1, 100)
    assert motion_features(original) == motion_features(reflected) == motion_features(paced)
    assert motion_features(original, timing=True) == motion_features(reflected, timing=True)
    assert motion_features(original, timing=True) != motion_features(paced, timing=True)


def test_additive_shape_projection_preserves_exact_temporal_coordinates():
    rng = Random(941)
    edge = (*([-0.0, 0.0, 1e-300, -1e-300] * 5), 1.0, -1.0, 0.0, 1e5, *([0.0] * 10))
    samples = [edge, _rotation(1, -1, 50)]
    samples.extend(tuple([rng.uniform(-1, 1) for _ in range(22)] + [2.0, 4.0] + [50.0] * 10)
                   for _ in range(64))

    for sample in samples:
        legacy = temporal_motion_features(sample)
        expected = legacy[:16] + legacy[19:]
        assert struct.pack(">28d", *shape_features(sample)) == struct.pack(">28d", *expected)
    with pytest.raises(ValueError, match="34-value"):
        shape_features(samples[0][:-1])


def test_archived_temporal_logistic_uses_projection_only_for_zero_nonshape_weights():
    weights = [0.03 * (index - 9) for index in range(31)]
    weights[16:19] = [0.0, -0.0, 0.0]
    artifact = {"kind": "rotation-temporal-v1", "timing": False,
                "estimator": {"kind": "logistic", "weights": weights, "bias": -0.1}}
    scorer = predictor_from_artifact(artifact)
    reference = _MotionPredictor(predictor_from_artifact(artifact["estimator"]), timing=False, temporal=True)
    rows = [_rotation(1, -1, 50), _rotation(0, 0, 100), _rotation(-1, 0.25, 15)]

    assert isinstance(scorer, _ShapeMotionPredictor)
    assert scorer.artifact() == artifact
    assert struct.pack(">3d", *scorer.score_batch(rows)) == struct.pack(">3d", *reference.score_batch(rows))
    assert [scorer.score(row) for row in rows] == scorer.score_batch(rows)

    changed = {**artifact, "estimator": {**artifact["estimator"],
                                        "weights": [*weights[:17], 0.1, *weights[18:]]}}
    amplitude_scorer = predictor_from_artifact(changed)
    assert type(amplitude_scorer) is _MotionPredictor
    assert amplitude_scorer.score(rows[0]) != scorer.score(rows[0])


def test_repeated_player_windows_keep_the_same_weight_and_prediction():
    rows = [
        LabelledSample("a", "Player", _rotation(1, -1, 50), "legit"),
        LabelledSample("b", "normal", _rotation(0.5, 1, 50), "legit"),
        LabelledSample("c", "other", _rotation(0.1, 0.1, 50), "cheat"),
    ]
    first = make_dataset(rows)
    duplicated = make_dataset(rows + [
        LabelledSample(f"a-{i}", "PLAYER", rows[0].features, "legit") for i in range(40)
    ])
    mass = Counter()
    for sample, weight in zip(duplicated.samples, player_weights(duplicated), strict=True):
        mass[sample.player_name.casefold()] += weight
    assert mass["player"] == pytest.approx(mass["normal"])

    trainer = MotionTrainer()
    original_model = train_model(first, trainer)
    alternate = train_model(duplicated, trainer)
    assert original_model.feature_dimensions == 34
    assert original_model.artifact["kind"] == "rotation-motion-v1"
    first_scorer = predictor_from_artifact(original_model.artifact)
    next_scorer = predictor_from_artifact(alternate.artifact)
    for row in rows:
        assert first_scorer.score(row.features) == pytest.approx(next_scorer.score(row.features))


def test_temporal_artifact_resolves_a_summary_collision_and_preserves_yaw_reflection():
    def sample(peak: int, direction: int = 1) -> tuple[float, ...]:
        axes = tuple(value for i in range(11) for value in (direction * (1.0 if i == peak else 0.25), 0.0))
        return (*axes, 1.0, 0.0, *((50.0,) * 10))

    early, nearer = sample(1), sample(3)
    assert motion_features(early) == motion_features(nearer)
    assert temporal_motion_features(early) != temporal_motion_features(nearer)
    assert temporal_motion_features(nearer) == temporal_motion_features(sample(3, direction=-1))

    dataset = make_dataset([
        LabelledSample("a", "first", early, "legit"),
        LabelledSample("b", "second", nearer, "cheat"),
    ])
    model = train_model(dataset, MotionTrainer(temporal=True))
    assert model.artifact["kind"] == "rotation-temporal-v1"
    scorer = predictor_from_artifact(model.artifact)
    normal, positive, mirrored = scorer.score_batch([early, nearer, sample(3, -1)])
    assert positive > normal
    assert positive == mirrored


def test_amplitude_regularization_damps_gain_changes_with_an_ordinary_temporal_artifact():
    raw = _rotation(1, 1, 50)

    def at_gain(peak: float) -> tuple[float, ...]:
        return (*raw[:22], peak, raw[23], *raw[24:])

    dataset = make_dataset([
        LabelledSample("a", "normal", at_gain(8), "legit"),
        LabelledSample("b", "positive", at_gain(10), "cheat"),
    ])
    baseline = train_model(dataset, MotionTrainer(temporal=True))
    control = train_model(dataset, AmplitudeRegularizedTrainer(0))
    stronger = train_model(dataset, AmplitudeRegularizedTrainer(4))

    assert baseline.artifact == control.artifact
    assert stronger.artifact["kind"] == "rotation-temporal-v1"
    assert stronger.feature_dimensions == 34
    assert stronger.model_id == train_model(dataset, AmplitudeRegularizedTrainer(4)).model_id
    probes = [at_gain(8), at_gain(10)]
    standard, varied = (predictor_from_artifact(model.artifact).score_batch(probes) for model in (baseline, stronger))
    assert 0 < varied[1] - varied[0] < standard[1] - standard[0]


def test_temporal_shape_keeps_attack_order_and_ignores_axis_signs_and_gain_metadata():
    def sample(peak: int, yaw_sign: int = 1, pitch_sign: int = 1,
               gains: tuple[float, float] = (1.0, 2.0)) -> tuple[float, ...]:
        axes = tuple(value for index in range(11) for value in (
            yaw_sign * (1.0 if index == peak else 0.25), pitch_sign * index / 10,
        ))
        return (*axes, *gains, *((50.0,) * 10))

    early, nearer = sample(1, pitch_sign=-1, gains=(0.5, 3.0)), sample(3)
    dataset = make_dataset([
        LabelledSample("a", "normal", early, "legit"),
        LabelledSample("b", "positive", nearer, "cheat"),
    ])
    model = train_model(dataset, TemporalShapeTrainer())
    scorer = predictor_from_artifact(model.artifact)
    assert model.artifact["kind"] == "rotation-temporal-v1"
    normal, positive, yaw_reflected, pitch_reflected = scorer.score_batch([
        early, nearer, sample(3, yaw_sign=-1, gains=(0.35, 3.5)),
        sample(3, pitch_sign=-1, gains=(1.75, 0.7)),
    ])
    assert positive > normal
    assert positive == yaw_reflected == pitch_reflected
    assert positive == scorer.score(nearer)


@pytest.mark.parametrize("timing", [False, True])
def test_temporal_features_match_prior_scalar_rounding_at_float_boundaries(timing):
    rng = Random(14)
    tiny = float.fromhex("0x0.0000000000001p-1022")
    rows = [_rotation(1.0, -1.0, 50.0), (*((tiny, -tiny, -0.0, 0.0) * 5), tiny, -tiny, 0.0, 1.0,
                                         *((50.0,) * 10))]
    rows.extend(tuple(rng.uniform(-1.0, 1.0) for _ in range(22)) + (1.0, 2.0, *((37.5,) * 10))
                for _ in range(30))
    expected = [_reference_features(row, timing) for row in rows]
    actual = [temporal_motion_features(row, timing) for row in rows]
    assert [struct.pack(f">{len(row)}d", *row) for row in actual] == [
        struct.pack(f">{len(row)}d", *row) for row in expected
    ]


def test_temporal_features_preserve_arithmetic_for_alternate_numeric_types():
    np = pytest.importorskip("numpy")
    regular = _rotation(1.0, -1.0, 50.0)
    odd = [np.float32(value) for value in regular]
    assert temporal_motion_features(odd) == _reference_features(odd, False)


def test_symmetric_amplitude_model_preserves_gain_evidence_under_pitch_reflection():
    raw = tuple(abs(value) if index < 22 and index % 2 else value
                for index, value in enumerate(_rotation(1, 1, 50)))
    high = (*raw[:22], 10.0, *raw[23:])
    reflected = tuple(-value if index < 22 and index % 2 else value for index, value in enumerate(high))
    low = (*reflected[:22], 8.0, *reflected[23:])
    dataset = make_dataset([
        LabelledSample("a", "normal", low, "legit"),
        LabelledSample("b", "positive", high, "cheat"),
    ])
    trainer = AmplitudeRegularizedTrainer(16, symmetric_pitch=True)
    model = train_model(dataset, trainer)
    scorer = predictor_from_artifact(model.artifact)
    control = train_model(dataset, AmplitudeRegularizedTrainer(16))
    control_scorer = predictor_from_artifact(control.artifact)
    assert model.model_id != control.model_id
    assert control_scorer.score(high) > control_scorer.score(reflected)
    assert scorer.score(low) < scorer.score(high) == scorer.score(reflected)
