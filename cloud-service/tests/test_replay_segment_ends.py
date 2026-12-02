import pytest

from app.replay import SECOND, _prepare_continuous, _trace_episodes


def _events(segment, start=0):
    rotations = [dict(kind="rotation", segment=segment, elapsed_nanos=start + sequence * SECOND // 10,
                      sequence=sequence, delta_yaw=-2.0, delta_pitch=3.0) for sequence in range(1, 12)]
    attack = dict(kind="attack", segment=segment, elapsed_nanos=start + 650_000_000, sequence=6)
    ready = dict(kind="window_ready", segment=segment, elapsed_nanos=start + 1_100_000_000, sequence=6)
    return [*rotations[:6], attack, *rotations[6:], ready]


def _trace(events):
    return dict(session_id="capture", player_key="player", label="legit", duration_nanos=6 * SECOND,
                dropped_events=0, recorded_window_readiness=True, events=events)


def test_explicit_end_filters_delayed_replies_before_reconnect_and_after_the_last_disconnect():
    trace = _trace([*_events("first"), *_events("second", 3 * SECOND)])
    arrivals = {("capture", "first"): [2_200_000_000], ("capture", "second"): [5_200_000_000]}
    legacy = _prepare_continuous(None, _trace_episodes(trace, {}), None, 0, 0.0, arrivals_by_connection=arrivals)
    assert [connection.times for connection in legacy.connections] == [[2_200_000_000], [5_200_000_000]]

    trace["segment_ends"] = {"first": 2 * SECOND, "second": 5 * SECOND}
    episodes = _trace_episodes(trace, {})
    prepared = _prepare_continuous(None, episodes, None, 0, 0.0, arrivals_by_connection=arrivals)
    assert [part.end for part in episodes] == [2 * SECOND, 5 * SECOND]
    assert [connection.times for connection in prepared.connections] == [[], []]
    assert prepared.counts["responses_after_recorded_reset"] == 2


@pytest.mark.parametrize("end", [SECOND, 4 * SECOND, True])
def test_segment_end_must_follow_its_events_and_precede_the_next_connection(end):
    trace = _trace([*_events("first"), *_events("second", 3 * SECOND)])
    trace["segment_ends"] = {"first": end}
    with pytest.raises(ValueError, match="out-of-order connection segment end"):
        _trace_episodes(trace, {})


def test_segment_cannot_reappear_after_another_segment():
    trace = _trace([*_events("first"), *_events("second", 2 * SECOND), *_events("first", 4 * SECOND)])
    with pytest.raises(ValueError, match="reuses a closed connection segment"):
        _trace_episodes(trace, {})
