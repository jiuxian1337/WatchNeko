from app.replay_transport import MILLISECOND, TransportProfile, simulate_delivery


def test_busy_player_does_not_block_a_different_batch():
    entries = [("one", 0), ("two", 0), ("one", 1), ("three", 1), ("four", 1), ("two", 2)]
    profile = TransportProfile(response_ns=100 * MILLISECOND, batch_size=2)

    result = simulate_delivery([(player, time * MILLISECOND) for player, time in entries], profile)

    assert result.arrival_times == tuple(time * MILLISECOND for time in (100, 100, 200, 101, 101, 200))
    assert result.dispatched_batches == 3


def test_queue_and_response_deadlines_are_tracked_separately():
    profile = TransportProfile(response_ns=90 * MILLISECOND, timeout_ns=100 * MILLISECOND, batch_size=1)
    result = simulate_delivery([("one", time * MILLISECOND) for time in (0, 1, 2, 3)], profile)

    assert result.arrival_times == (90 * MILLISECOND, None, None, None)
    assert result.expired_in_flight == 1
    assert result.expired_in_queue == 1
    assert result.queue_rejections == 1


def test_pending_tail_expires_if_batch_response_is_late():
    profile = TransportProfile(response_ns=90 * MILLISECOND, timeout_ns=100 * MILLISECOND, batch_size=8)
    result = simulate_delivery([("one", 0)], profile)

    assert result.arrival_times == (None,)
    assert result.dispatched_batches == 1
    assert result.expired_in_flight == 1


def test_burst_gathering_can_fill_the_cap_and_uses_a_bounded_wait():
    profile = TransportProfile(response_ns=10 * MILLISECOND, batch_size=2, maximum_batch_size=4)
    entries = [("one", 0), ("two", 0), ("three", MILLISECOND // 4), ("four", MILLISECOND // 2)]

    full = simulate_delivery(entries, profile)
    partial = simulate_delivery(entries[:3], profile)

    assert full.dispatched_batches == partial.dispatched_batches == 1
    assert full.arrival_times == (10 * MILLISECOND + MILLISECOND // 2,) * 4
    assert partial.arrival_times == (11 * MILLISECOND,) * 3


def test_an_idle_player_can_send_while_another_player_waits_on_its_request():
    profile = TransportProfile(response_ns=200 * MILLISECOND, batch_wait_ns=25 * MILLISECOND)
    submissions = [("busy", 0), ("busy", 30 * MILLISECOND), ("other", 70 * MILLISECOND)]
    result = simulate_delivery(submissions, profile)
    assert result.arrival_times == tuple(time * MILLISECOND for time in (225, 425, 295))
    assert result.dispatched_batches == 3


def test_zero_batch_wait_trades_fewer_waiting_milliseconds_for_more_requests():
    submissions = [("one", 0), ("one", 10 * MILLISECOND)]
    eager = simulate_delivery(submissions, TransportProfile(response_ns=40 * MILLISECOND, batch_wait_ns=0))
    standard = simulate_delivery(submissions, TransportProfile(response_ns=40 * MILLISECOND))
    assert eager.arrival_times == (40 * MILLISECOND, 80 * MILLISECOND)
    assert standard.arrival_times == (140 * MILLISECOND,) * 2
    assert eager.dispatched_batches == 2 and standard.dispatched_batches == 1


def test_oversized_batch_advice_lowers_the_next_flush_threshold():
    entries = [(player, 0) for player in "abcd"] + [(player, 5 * MILLISECOND) for player in "efg"]
    profile = TransportProfile(response_ns=10 * MILLISECOND, batch_size=4, maximum_batch_size=8,
                               batch_wait_ns=10 * MILLISECOND, quota_samples=3, quota_window_seconds=2)

    result = simulate_delivery(entries, profile)

    assert result.arrival_times == (None,) * 4 + (21 * MILLISECOND,) * 3
    assert (result.dispatched_batches, result.http_429_responses) == (2, 1)
    assert (result.server_accepted_windows, result.quota_rejected_windows) == (3, 4)


def test_quota_resume_wakes_queued_windows_with_time_left():
    entries = [("player", time * MILLISECOND) for time in (0, 1, 1, 2, 501, 502)]
    profile = TransportProfile(response_ns=0, timeout_ns=1500 * MILLISECOND, batch_size=1, batch_wait_ns=0,
                               quota_samples=1, quota_window_seconds=2)

    result = simulate_delivery(entries, profile)

    assert result.arrival_times == (0, None, None, None, None, 2001 * MILLISECOND)
    assert result.expired_in_queue == 1
    assert result.quota_pause_rejections == 2
    assert (result.http_429_responses, result.quota_rejected_windows) == (1, 1)


def test_quota_recovery_rotates_past_the_last_accepted_player():
    entries = [(player, time * MILLISECOND) for time in (0, 10, 500) for player in "dcba"]
    profile = TransportProfile(response_ns=5 * MILLISECOND, batch_size=4, batch_wait_ns=0,
                               quota_samples=2, quota_window_seconds=1)

    result = simulate_delivery(entries, profile)

    assert result.arrival_times == (None,) * 6 + (15 * MILLISECOND,) * 2 + (1025 * MILLISECOND,) * 2 + (None,) * 2
    assert (result.dispatched_batches, result.http_429_responses) == (5, 3)
    assert result.quota_rejected_windows == 8


def test_recovery_uses_newer_windows_when_a_player_queue_fills_in_the_pause():
    entries = [("guide", 0), ("other", MILLISECOND)]
    entries.extend(("player", time * MILLISECOND) for time in (507, 508, 1000, 1100))
    profile = TransportProfile(response_ns=5 * MILLISECOND, timeout_ns=1500 * MILLISECOND,
                               batch_size=1, batch_wait_ns=0, quota_samples=1, quota_window_seconds=2)

    result = simulate_delivery(entries, profile)

    assert result.arrival_times == (5 * MILLISECOND, None, None, None, 2011 * MILLISECOND, None)
    assert result.quota_queue_replacements == 2
    assert result.queue_rejections == result.expired_in_queue == result.expired_in_flight == 0
    assert result.quota_rejected_windows == 2


def test_requests_can_be_dispatched_while_quota_advice_is_in_flight():
    entries = [(player, time * MILLISECOND) for player, time in zip("abcd", (0, 1, 100, 102), strict=True)]
    profile = TransportProfile(response_ns=100 * MILLISECOND, timeout_ns=1000 * MILLISECOND, batch_size=1,
                               batch_wait_ns=0, quota_samples=1, quota_window_seconds=2)

    result = simulate_delivery(entries, profile)

    assert result.arrival_times == (100 * MILLISECOND, None, None, None)
    assert (result.dispatched_batches, result.http_429_responses, result.quota_pause_rejections) == (3, 2, 1)


def test_unreceived_responses_still_account_for_server_quota():
    profile = TransportProfile(response_ns=100 * MILLISECOND, timeout_ns=100 * MILLISECOND, batch_size=1,
                               batch_wait_ns=0, quota_samples=1, quota_window_seconds=2)

    result = simulate_delivery([("a", 0), ("b", MILLISECOND)], profile)

    assert result.arrival_times == (None, None)
    assert (result.dispatched_batches, result.server_accepted_windows, result.expired_in_flight) == (2, 1, 2)
    assert result.http_429_responses == result.quota_pause_rejections == 0


def test_buffered_submission_keeps_its_original_deadline():
    submissions = [("first", 90 * MILLISECOND), ("second", 90 * MILLISECOND), ("third", 110 * MILLISECOND)]
    profile = TransportProfile(response_ns=40 * MILLISECOND, timeout_ns=100 * MILLISECOND, batch_size=1)

    result = simulate_delivery(submissions, profile, original_ready_times=(0, 90 * MILLISECOND, 0))

    assert result.arrival_times == (None, 130 * MILLISECOND, None)
    assert result.server_accepted_windows == 2
    assert result.expired_in_queue == result.expired_in_flight == 1


def test_buffered_windows_can_expire_behind_a_fresher_queued_window():
    submissions = [("one", at * MILLISECOND) for at in (0, 50, 50, 75)]
    original = [at * MILLISECOND for at in (0, 50, -140, 75)]
    profile = TransportProfile(response_ns=90 * MILLISECOND, timeout_ns=200 * MILLISECOND, batch_size=1)

    result = simulate_delivery(submissions, profile, original_ready_times=original)

    assert result.arrival_times == (90 * MILLISECOND, 180 * MILLISECOND, None, 270 * MILLISECOND)
    assert result.expired_in_queue == 1
    assert result.queue_rejections == 0


def test_quota_pause_uses_the_remaining_time_of_a_buffered_window():
    submissions = [("one", at * MILLISECOND) for at in (0, 1, 700, 702)]
    original = [at * MILLISECOND for at in (0, 1, 0, 702)]
    profile = TransportProfile(response_ns=0, timeout_ns=1500 * MILLISECOND, batch_size=1, batch_wait_ns=0,
                               quota_samples=1, quota_window_seconds=2)

    result = simulate_delivery(submissions, profile, original_ready_times=original)

    assert result.arrival_times == (0, None, None, 2001 * MILLISECOND)
    assert result.quota_pause_rejections == 1
    assert result.expired_in_queue == 0


def test_coordinated_dispatch_limits_batch_size_and_wakes_on_quota_release():
    profile = TransportProfile(response_ns=50 * MILLISECOND, batch_size=4, batch_wait_ns=0,
                               quota_samples=2, quota_window_seconds=0.8)
    result = simulate_delivery([(player, 0) for player in "abcd"], profile, coordinate_quota=True)
    assert result.arrival_times == tuple(value * MILLISECOND for value in (50, 50, 850, 850))
    assert result.server_accepted_windows == 4
    assert result.dispatched_batches == 2 and result.http_429_responses == 0


def test_coordinated_dispatch_respects_deadlines_while_waiting_for_quota():
    profile = TransportProfile(response_ns=50 * MILLISECOND, timeout_ns=500 * MILLISECOND,
                               batch_size=4, batch_wait_ns=0, quota_samples=2, quota_window_seconds=0.8)
    result = simulate_delivery([(player, 0) for player in "abcd"], profile, coordinate_quota=True)
    assert result.arrival_times == (50 * MILLISECOND, 50 * MILLISECOND, None, None)
    assert result.server_accepted_windows == 2
    assert result.expired_in_queue == 2 and result.expired_in_flight == result.http_429_responses == 0


def test_deadline_estimate_drops_doomed_head_before_it_blocks_a_newer_window():
    profile = TransportProfile(response_ns=90 * MILLISECOND, timeout_ns=100 * MILLISECOND, batch_size=1)
    submissions = [("one", time * MILLISECOND) for time in (0, 10, 85)]
    reference = simulate_delivery(submissions, profile)
    estimated = simulate_delivery(submissions, profile, response_estimate_ns=90 * MILLISECOND)
    assert reference.arrival_times == (90 * MILLISECOND, None, None)
    assert estimated.arrival_times == (90 * MILLISECOND, None, 180 * MILLISECOND)
    assert estimated.estimated_deadline_skips == 1 and estimated.expired_in_flight == 0


def test_response_estimate_caps_batch_wait_before_the_strict_deadline():
    profile = TransportProfile(response_ns=90 * MILLISECOND, timeout_ns=100 * MILLISECOND,
                               batch_size=8, batch_wait_ns=25 * MILLISECOND)
    result = simulate_delivery([("one", 0)], profile, response_estimate_ns=90 * MILLISECOND)
    assert result.arrival_times == (100 * MILLISECOND - 1,)
    assert result.estimated_deadline_skips == result.expired_in_flight == 0
