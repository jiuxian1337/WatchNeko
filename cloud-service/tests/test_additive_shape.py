import json
from struct import pack

import numpy as np
import pytest

from app import additive_shape as additive_runtime
from app.additive_shape import AdditiveShapePredictor, predictor_from_additive_shape_artifact, score_additive_members
from app.motion import shape_features


def _window(value):
    yaw = [1.0] + [value] * 10
    pitch = [0.0] * 11
    return [angle for pair in zip(yaw, pitch, strict=True) for angle in pair] + [1.0, 0.0] + [50.0] * 10



def test_shape_features_keep_first_and_second_order_phases_in_axis_order():
    yaw = [1., .3, -.2, -.4, .1, .9, .25, -.4, -.7, -.9, -.1]
    pitch = [-.2, -.4, .25, .7, .5, .4, .3, -.5, .3, -.65, 1.]
    row = [angle for pair in zip(yaw, pitch, strict=True) for angle in pair] + [1.0, 1.0] + [50.0] * 10
    shape = shape_features(row)

    expected = []
    for values in (yaw, pitch):
        first = np.diff(values)
        expected.append([float(np.abs(phase).mean()) for differences in (first, np.diff(first))
                         for phase in (differences[:3], differences[3:-3], differences[-3:])])
    assert shape[16:22] == pytest.approx(expected[0])
    assert shape[22:28] == pytest.approx(expected[1])


def test_additive_members_share_shape_extraction_and_preserve_score_bytes(monkeypatch):
    rows = [_window(value) for value in (0.0, 0.5, 1.0, 0.2)]
    width = len(shape_features(rows[0]))
    members = [
        AdditiveShapePredictor(tuple((-1) ** index * index / 100 for index in range(width)),
                               0.125, ((0, 0.6, 0.9), (3, 0.05, -0.825))),
        AdditiveShapePredictor((0.0,) * width, -100.0, ()),
        AdditiveShapePredictor((0.0,) * width, 100.0, ()),
    ]
    expected = [member.score_batch(rows) for member in members]
    restored = [predictor_from_additive_shape_artifact(json.loads(json.dumps(member.artifact(), allow_nan=False)))
                for member in members]
    assert [member.score_batch(rows) for member in restored] == expected
    extracted = []

    def counted_shape(row):
        extracted.append(id(row))
        return shape_features(row)

    monkeypatch.setattr(additive_runtime, "shape_features", counted_shape)
    actual = score_additive_members(members, rows)
    assert [[pack("!d", score) for score in member] for member in actual] == [
        [pack("!d", score) for score in member] for member in expected
    ]
    assert extracted == [id(row) for row in rows]
    assert score_additive_members(members, []) == [[], [], []]
    assert score_additive_members([], rows) == []
    assert extracted == [id(row) for row in rows]
