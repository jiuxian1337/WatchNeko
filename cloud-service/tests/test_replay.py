import hashlib
import json
import math
from collections import Counter
from dataclasses import replace
from pathlib import Path
from random import Random

import pytest

from app.evidence import covered_alert_times, decaying_cusum, first_alert_boundary, mean_score_limits, regular_vote_ends
from app.replay import (
    ATTACK_GAP_STUDY_RATIO, SECOND, VOTE_AGE_STUDY_MS, AngularAxis, Candidate, Episode, TargetGeometry, Window, _alert_times,
    _budgeted_evidence_study, _calibrate, _calibrated_vote_cutoff, _calibrated_vote_region, _dataset,
    _continuous_metrics, _continuous_vote_metrics, _family_training_weights, _features, _paired_comparison,
    _audit_frozen_captures, _capture_identity, _groups, _timestamp_ns,
    _partition, _prepare_continuous,
    _retune_continuous, _rotation_training_weights,
    _scores, _summarize,
    _summarize_continuous, _target_geometry, _trace_episodes,
    architecture_candidates, evaluate, load_manifest, select_architecture, split_episodes,
)
from app.schemas import Thresholds, VerdictLabel
from app.replay_transport import MILLISECOND, TransportProfile
from app.train import LogisticTrainer, TrainedModel, _LogisticPredictor, artifact_bytes, player_weights


def test_v2_features_match_the_shared_rotation_fixture():
    fixture = Path(__file__).resolve().parents[2] / "contract/fixtures/v2/rotation_sample.json"
    case = json.loads(fixture.read_text(encoding="utf-8"))
    assert list(_features(case["rotations"])) == case["features_v2"]


def _trace(player: int, positive: bool):
    events = []
    sign = 1 if positive else -1
    for index in range(1, 32):
        frame = dict(segment="connection", elapsed_nanos=index * 50_000_000, sequence=index)
        events.append(dict(frame, kind="rotation", delta_yaw=sign * index, delta_pitch=-sign))
        if 6 <= index <= 25:
            events.append(dict(frame, kind="attack"))
    return {
        "session_id": f"{player}-{positive}", "player_key": str(player),
        "label": "cheat" if positive else "legit",
        "duration_nanos": 2_000_000_000, "dropped_events": 0, "events": events,
    }


def _episode(player: int, positive: bool):
    return _trace_episodes(_trace(player, positive), {})


def _high_score_model() -> TrainedModel:
    return TrainedModel("fixture", "dataset", "fixture", Thresholds(cheat_like=0.8, legit_like=0.2),
                        {"kind": "logistic", "weights": [0.0] * 34, "bias": 3.0}, 34)


def test_shared_gateway_arrivals_are_used_for_label_attribution_and_segment_reset():
    episode = _episode(0, False)[0]
    connection = episode.connection
    assert connection is not None
    first = connection.windows[0].ready + 200 * MILLISECOND
    reset_at = connection.windows[2].ready + 200 * MILLISECOND
    episode = replace(episode, connection=replace(connection, next_segment_at=reset_at))
    arrivals = [None] * len(connection.windows)
    arrivals[0], arrivals[2] = first, reset_at
    replay = _prepare_continuous(_high_score_model(), [episode], None, 0, 0.0,
                                 arrivals_by_connection={(episode.trace_id, episode.segment): arrivals})
    assert replay.connections[0].stream.windows == connection.windows[:1]
    assert replay.times_by_part == [[first]]
    assert replay.transport == {"available_windows": len(arrivals), "delivered_windows": 1,
                                "discarded_after_recorded_reset": 1}


def test_rotation_training_weights_conserve_exposure_and_player_mass():
    normal = _episode(0, False)[0]
    positive = _episode(1, True)[0]
    normal = replace(normal, windows=tuple(replace(window, anchor=anchor)
                                          for window, anchor in zip(normal.windows[:3], (5, 6, 30), strict=True)))
    positive = replace(positive, windows=(replace(positive.windows[0], anchor=None),))
    dataset = _dataset([positive, normal], 34)

    full = _rotation_training_weights([normal, positive], dataset, 1.0)
    half = _rotation_training_weights([normal, positive], dataset, 0.5)
    baseline = player_weights(dataset)

    assert full == pytest.approx([6 / 23, 6 / 23, 11 / 23, 1.0])
    assert half == pytest.approx([(standard + weighted) / 2 for standard, weighted in zip(baseline, full, strict=True)])
    assert sum(half[:3]) == pytest.approx(1.0)


def test_family_training_weights_balance_named_families_and_players_within_each_family():
    types = ("A", " a ", "b", "unspecified")
    fitting = [*_episode(0, False), *(replace(_episode(player, True)[0], cheat_type=kind)
                                     for player, kind in enumerate(types, start=1))]
    dataset = _dataset(fitting, 34)
    base = _rotation_training_weights(fitting, dataset, 0.5)
    balanced = _family_training_weights(fitting, dataset, base)
    before, after = Counter(), Counter()
    for sample, original, weighted in zip(dataset.samples, base, balanced, strict=True):
        before[sample.player_name] += original
        after[sample.player_name] += weighted

    assert after["0"] == pytest.approx(before["0"])
    assert after["4"] == pytest.approx(before["4"])
    assert after["1"] == pytest.approx(after["2"])
    assert after["1"] + after["2"] == pytest.approx(after["3"])
    assert sum(balanced) == pytest.approx(sum(base))
    one_named_family = [replace(episode, cheat_type=None) if episode.player == "3" else episode for episode in fitting]
    assert _family_training_weights(one_named_family, dataset, base) == base


@pytest.mark.parametrize("cutoff", [math.inf, 1.4])
@pytest.mark.parametrize("rotation_clock", [False, True])
def test_decaying_cusum_matches_all_unexpired_suffixes_after_resets(cutoff, rotation_clock):
    rng = Random(83)
    attack_times = [0]
    for _ in range(180):
        attack_times.append(attack_times[-1] + rng.choice([0, 70, 200, 340, 3100]) * MILLISECOND)
    increments = [rng.uniform(-1, 1) for _ in attack_times]
    age = 3000 * MILLISECOND
    half_life = 16 if rotation_clock else 750 * MILLISECOND
    positions = attack_times
    if rotation_clock:
        positions = [0]
        for _ in range(len(attack_times) - 1):
            positions.append(positions[-1] + rng.choice([0, 1, 20, 77]))
    earliest = 0

    for end, actual_start, total in decaying_cusum(increments, attack_times, half_life=half_life,
                                                    max_age_ns=age, cutoff=cutoff,
                                                    decay_positions=positions if rotation_clock else None,
                                                    max_decay_age=64 if rotation_clock else None):
        earliest = next(index for index in range(earliest, end + 1)
                        if attack_times[end] - attack_times[index] <= age
                        and (not rotation_clock or positions[end] - positions[index] <= 64))
        suffixes = {start: max(0.0, math.fsum(
            increments[index] * math.exp2((positions[index] - positions[end]) / half_life)
            for index in range(start, end + 1)
        )) for start in range(earliest, end + 1)}
        expected = max(suffixes.values())
        assert total == pytest.approx(expected, abs=1e-12)
        assert total == pytest.approx(suffixes[actual_start], abs=1e-12)
        assert (total >= cutoff) == (expected >= cutoff)
        if expected >= cutoff:
            earliest = end + 1


def test_decaying_cusum_preserves_single_window_limit_after_history_expires():
    half = 1.010144927536232 / 2
    updates = list(decaying_cusum((half, half, 0.0, 1.0), (0, 0, 1, 3), half_life=16, max_age_ns=2,
                                  decay_positions=(0, 0, 0, 0)))
    assert updates[-1] == (3, 3, 1.0)


def test_decaying_cusum_uses_each_cutoff_and_resets_before_the_next_verdict():
    updates = list(decaying_cusum([0.6] * 4, [0, 0, 0, 0], half_life=1, max_age_ns=1,
                                  cutoff_by_window=[2.0, 1.0, 1.0, 1.0]))
    assert updates == [(0, 0, 0.6), (1, 0, 1.2), (2, 2, 0.6), (3, 2, 1.2)]


def test_explicit_empty_intervals_keep_a_pending_capture_unlabelled():
    trace = _trace(0, False)
    assert _trace_episodes(trace, {})[0].label == "legit"
    assert _trace_episodes(trace, {"intervals": []}) == []
    with pytest.raises(ValueError, match="labelled intervals must be a list"):
        _trace_episodes(trace, {"intervals": None})


def test_continuous_replay_is_invariant_to_splitting_a_normal_annotation():
    trace = _trace(0, False)
    intervals = [{"start_ms": 0, "end_ms": 800, "label": "legit"},
                 {"start_ms": 800, "end_ms": 2000, "label": "legit"}]
    parts = _trace_episodes(trace, {"intervals": intervals})
    model = _high_score_model()
    isolated = _summarize(parts, _scores(model, parts), model.thresholds)
    continuous = _continuous_metrics(model, parts, 1.0, None, 0)
    unsplit = _continuous_metrics(model, _trace_episodes(trace, {}), 1.0, None, 0)

    assert (isolated["scored_windows"], isolated["false_alerts"]) == (10, 0)
    assert (continuous["scored_windows"], continuous["false_alerts"]) == (20, 1)
    assert continuous["false_alerts"] == unsplit["false_alerts"]
    assert continuous["normal_hours"] == unsplit["normal_hours"]
    assert continuous["continuous_replay_counts"]["scored_windows_crossing_annotation"] == 10
    assert continuous["continuous_replay_counts"]["false_alerts_with_only_labelled_normal_support"] == 1


def test_continuous_normal_exposure_includes_a_labelled_tail_with_no_new_attacks():
    trace = _trace(0, False)
    entry = {"intervals": [{"start_ms": 0, "end_ms": 1300, "label": "legit"},
                           {"start_ms": 1300, "end_ms": 2000, "label": "legit"}]}
    parts = _trace_episodes(trace, entry)
    assert parts[-1].attacks == ()
    model = _high_score_model()
    report = _continuous_metrics(model, parts, 1.0, None, 0)
    unsplit = _continuous_metrics(model, _trace_episodes(trace, {}), 1.0, None, 0)
    assert report["normal_hours"] == unsplit["normal_hours"]
    assert report["eligible_attacks"] == unsplit["eligible_attacks"]


def test_anchor_timeout_applies_before_windows_are_submitted_for_inference():
    trace = _trace(0, False)
    expires_at_250 = _trace_episodes(trace, {}, anchor_timeout_ns=250 * MILLISECOND)[0]
    accepts_at_251 = _trace_episodes(trace, {}, anchor_timeout_ns=251 * MILLISECOND)[0]
    assert len(expires_at_250.attacks) == len(accepts_at_251.attacks) == 20
    assert len(expires_at_250.connection.windows) == 0
    assert len(accepts_at_251.connection.windows) == 20


@pytest.mark.parametrize("recorded_readiness", [False, True])
def test_repeated_attack_anchor_preserves_exposure_and_later_positive_interval(recorded_readiness):
    trace = _trace(0, False)
    trace["duration_nanos"] = 12 * SECOND
    trace["events"] = [event for event in trace["events"]
                       if (event["kind"] == "rotation" and event["sequence"] <= 11)
                       or (event["kind"] == "attack" and event["sequence"] == 6)]
    later_attacks = [350, 3300, 6300, 9300]
    trace["events"].extend({"kind": "attack", "segment": "connection", "sequence": 6,
                            "elapsed_nanos": at * MILLISECOND} for at in later_attacks)
    if recorded_readiness:
        trace["recorded_window_readiness"] = True
        trace["events"].append({"kind": "window_ready", "segment": "connection", "sequence": 6,
                                "elapsed_nanos": 600 * MILLISECOND})
    trace["events"].sort(key=lambda event: event["elapsed_nanos"])
    entry = {"intervals": [{"start_ms": 0, "end_ms": 7500, "label": "legit"},
                           {"start_ms": 7500, "end_ms": 12000, "label": "cheat"}]}

    normal, positive = _trace_episodes(trace, entry)

    assert normal.connection is positive.connection
    assert normal.connection.attacks == tuple(at * MILLISECOND for at in (300, *later_attacks))
    assert len(normal.connection.windows) == len(normal.windows) == 1
    first_window, = normal.windows
    assert first_window.attack == 300 * MILLISECOND
    assert first_window.ready == (600 if recorded_readiness else 550) * MILLISECOND
    assert normal.attacks == tuple(at * MILLISECOND for at in (300, 350, 3300, 6300))
    assert positive.attacks == (9300 * MILLISECOND,)
    assert positive.windows == ()
    report = _continuous_metrics(_high_score_model(), [normal, positive], 1.0, None, 0)
    assert report["normal_hours"] == pytest.approx(7.2 / 3600)
    assert report["cheat_players"] == 1
    assert report["player_macro_recall_at_30s"] == 0.0


def test_recorded_readiness_controls_sampling_and_preserves_the_feature_label():
    trace = _trace(0, False)
    trace["recorded_window_readiness"] = True
    trace["events"].extend([
        {"kind": "window_ready", "segment": "connection", "sequence": 6, "elapsed_nanos": 600 * MILLISECOND},
        {"kind": "window_ready", "segment": "connection", "sequence": 12, "elapsed_nanos": 900 * MILLISECOND},
    ])
    trace["events"].sort(key=lambda event: event["elapsed_nanos"])
    entry = {"intervals": [{"start_ms": 0, "end_ms": 575, "label": "legit"},
                           {"start_ms": 575, "end_ms": 2000, "label": "legit"}]}
    parts = _trace_episodes(trace, entry)
    assert [window.anchor for window in parts[0].connection.windows] == [6, 12]
    assert [window.anchor for window in parts[0].windows] == [6]
    assert parts[0].windows[0].input_end == 550 * MILLISECOND
    assert parts[0].windows[0].ready == 600 * MILLISECOND
    assert len(_trace_episodes(trace, {}, anchor_timeout_ns=251 * MILLISECOND)[0].windows) == 20


def test_enriched_replay_keeps_rotation_windows_and_uses_manifest_metadata_defaults(tmp_path):
    trace = _trace(0, False)
    legacy, = _trace_episodes(trace, {})
    trace.update(schema_version=2, metadata={"server_id": "recorded-server", "match_id": "recorded-match",
                                            "source_id": "source-recording", "recorded_at": "2026-11-30T00:00:00Z",
                                            "plugin_version": "example-build"})
    trace["events"].extend({"kind": kind, "segment": "connection", "elapsed_nanos": at * MILLISECOND}
                           for kind, at in (("movement", 1600), ("damage", 1900)))
    recording = tmp_path / "recording.json"
    recording.write_text(json.dumps(trace), encoding="utf-8")
    manifest = tmp_path / "manifest.json"
    manifest.write_text(json.dumps({"recordings": [{"path": recording.name, "server_id": "reviewed-server"}]}),
                        encoding="utf-8")
    identities = []
    entries = []

    replayed, = load_manifest(manifest, identities=identities, on_capture=lambda _, entry: entries.append(entry))

    assert replayed.windows == legacy.windows
    assert replayed.connection.attacks == legacy.connection.attacks
    assert replayed.end == 1900 * MILLISECOND + 1
    start = _timestamp_ns("2026-11-30T00:00:00Z")
    assert replayed.recorded_ns == (start, start + trace["duration_nanos"])
    assert replayed.server == "reviewed-server"
    assert replayed.match == identities[0].match == "recorded-match"
    assert replayed.source_id == identities[0].source_id == "source-recording"
    assert entries[0]["plugin_version"] == "example-build"


def test_recorded_label_marks_keep_known_ranges_and_exact_nanosecond_boundaries():
    trace = _trace(0, False)
    cheat_start = 800 * MILLISECOND + 1
    trace["label_marks"] = [
        {"elapsed_nanos": 350 * MILLISECOND, "label": "legit", "evidence": "review started"},
        {"elapsed_nanos": 600 * MILLISECOND, "label": "unknown"},
        {"elapsed_nanos": cheat_start, "label": "legit"},
        {"elapsed_nanos": cheat_start, "label": "cheat", "evidence": "feature enabled"},
        {"elapsed_nanos": 1450 * MILLISECOND, "label": "legit"},
        {"elapsed_nanos": trace["duration_nanos"], "label": "cheat"},
    ]

    first, positive, tail = _trace_episodes(trace, {"cheat_type": "assisted"})

    assert (first.label, first.end) == ("legit", 600 * MILLISECOND)
    assert [window.anchor for window in first.windows] == [6]
    assert (positive.label, positive.cheat_type, positive.start, positive.end) == (
        "cheat", "assisted", cheat_start, 1450 * MILLISECOND,
    )
    assert positive.attacks[0] == 850 * MILLISECOND
    assert (tail.label, tail.start, tail.attacks) == ("legit", 1450 * MILLISECOND, ())
    assert first.connection is positive.connection is tail.connection
    assert first.trace_cheat_types == {"assisted"}


def test_explicit_manifest_labels_override_live_marks_and_empty_intervals_stay_pending():
    trace = _trace(0, True)
    trace["label_marks"] = [{"elapsed_nanos": 0, "label": "unknown"}]
    assert _trace_episodes(trace, {}) == []
    reviewed = {"intervals": [{"start_ms": 0, "end_ms": 1800, "label": "legit"}]}

    reviewed_episode, = _trace_episodes(trace, reviewed)

    assert reviewed_episode.label == "legit"
    assert reviewed_episode.trace_cheat_types == frozenset()
    del trace["label_marks"]
    assert _trace_episodes(trace, {})[0].label == "cheat"
    assert _trace_episodes(trace, {"intervals": []}) == []


@pytest.mark.parametrize("marks", [
    {},
    [2],
    [{"elapsed_nanos": True, "label": "legit"}],
    [{"elapsed_nanos": -1, "label": "legit"}],
    [{"elapsed_nanos": 2 * SECOND + 1, "label": "legit"}],
    [{"elapsed_nanos": 2, "label": "cheat"}, {"elapsed_nanos": 1, "label": "legit"}],
    [{"elapsed_nanos": 1, "label": "safe"}],
    [{"elapsed_nanos": 1, "label": "legit", "evidence": 2}],
])
def test_invalid_live_label_marks_are_rejected_before_default_labels_are_used(marks):
    trace = _trace(0, False)
    trace["label_marks"] = marks

    with pytest.raises(ValueError, match="recording label"):
        _trace_episodes(trace, {})
    assert _trace_episodes(trace, {"intervals": []}) == []


@pytest.mark.parametrize(("kind", "segment", "elapsed_ms", "message"), [
    ("movement", "connection", 100, "invalid replay event or timestamp"),
    ("damage", "connection", 2100, "invalid replay event or timestamp"),
    ("movement", "other", 1600, "reuses a closed connection segment"),
])
def test_enriched_events_follow_replay_chronology(kind, segment, elapsed_ms, message):
    trace = _trace(0, False)
    trace["schema_version"] = 2
    trace["events"].append({"kind": kind, "segment": segment, "elapsed_nanos": elapsed_ms * MILLISECOND})
    if segment == "other":
        trace["events"].append({"kind": "damage", "segment": "connection", "elapsed_nanos": 1700 * MILLISECOND})

    with pytest.raises(ValueError, match=message):
        _trace_episodes(trace, {})


def test_recorded_readiness_rejects_a_marker_without_matching_inputs():
    trace = _trace(0, False)
    trace["recorded_window_readiness"] = True
    trace["events"].append({"kind": "window_ready", "segment": "connection", "sequence": 26,
                            "elapsed_nanos": 1600 * MILLISECOND})
    with pytest.raises(ValueError, match="no distinct prior attack"):
        _trace_episodes(trace, {})


def test_shorter_horizon_recomputes_readiness_and_uses_only_available_input():
    trace = _trace(0, False)
    trace["recorded_window_readiness"] = True
    trace["events"].append({"kind": "window_ready", "segment": "connection", "sequence": 6,
                            "elapsed_nanos": 600 * MILLISECOND})
    trace["events"].sort(key=lambda event: event["elapsed_nanos"])
    short = _trace_episodes(trace, {}, post_attack_updates=2)[0].windows[0]
    assert short.anchor == 6
    assert short.ready == 400 * MILLISECOND
    assert len(short.features) == 25
    for event in trace["events"]:
        if event["kind"] == "rotation" and event["sequence"] > 8:
            event["delta_yaw"] *= 5
    assert _trace_episodes(trace, {}, post_attack_updates=2)[0].windows[0] == short
    assert _trace_episodes(trace, {})[0].windows[0].ready == 600 * MILLISECOND


def test_continuous_replay_attributes_an_alert_to_earlier_labelled_cheat_support():
    trace = _trace(0, True)
    trace["events"] = [event for event in trace["events"] if event["kind"] != "attack" or event["sequence"] <= 15]
    intervals = [{"start_ms": 0, "end_ms": 700, "label": "cheat"},
                 {"start_ms": 700, "end_ms": 2000, "label": "legit"}]
    report = _continuous_metrics(_high_score_model(), _trace_episodes(trace, {"intervals": intervals}), 1.0, None, 0)

    assert report["false_alerts"] == 0
    assert report["cheat_types"]["unspecified"]["within_30s"] == 1
    assert report["continuous_replay_counts"]["normal_trigger_with_labelled_cheat_support"] == 1
    assert report["continuous_replay_counts"]["positive_alerts_arriving_after_interval"] == 1


def test_mean_votes_attribute_across_annotations_and_obey_the_same_attack_age_limit():
    trace = _trace(0, True)
    trace["events"] = [event for event in trace["events"] if event["kind"] != "attack" or event["sequence"] <= 15]
    parts = _trace_episodes(trace, {"intervals": [{"start_ms": 0, "end_ms": 700, "label": "cheat"},
                                                {"start_ms": 700, "end_ms": 2000, "label": "legit"}]})
    model = replace(_high_score_model(), artifact={"kind": "logistic", "weights": [0.0] * 34, "bias": 1.0})
    prepared = _prepare_continuous(model, parts, None, 0, 0.0)
    timing_limited = _prepare_continuous(model, parts, None, 350 * MILLISECOND, 0.0)

    regular = _summarize_continuous(prepared, model.thresholds, 1.0, confidence=True)
    mean = _summarize_continuous(prepared, model.thresholds, 1.0, confidence=True, mean_threshold=0.7)
    aged_mean = _summarize_continuous(timing_limited, model.thresholds, 1.0, confidence=True, mean_threshold=0.7)

    assert regular["player_macro_recall_at_30s"] == 0
    assert mean["player_macro_recall_at_30s"] == 1
    assert mean["false_alerts"] == 0
    assert mean["continuous_replay_counts"]["normal_trigger_with_labelled_cheat_support"] == 1
    assert mean["continuous_replay_counts"]["positive_alerts_arriving_after_interval"] == 1
    assert aged_mean["player_macro_recall_at_30s"] == 0


def test_continuous_replay_charges_unlabelled_support_to_the_conservative_budget():
    trace = _trace(0, False)
    trace["events"] = [event for event in trace["events"] if event["kind"] != "attack" or event["sequence"] <= 15]
    entry = {"intervals": [{"start_ms": 650, "end_ms": 2000, "label": "legit"}]}
    report = _continuous_metrics(_high_score_model(), _trace_episodes(trace, entry), 1.0, None, 0)

    assert report["scored_windows"] == 3
    assert report["false_alerts"] == 1
    assert report["false_alert_budget_evidence"]["status"] == "observed_rate_exceeds_budget"
    assert report["continuous_replay_counts"]["unlabelled_scored_windows"] == 7
    assert report["continuous_replay_counts"]["false_alerts_with_unverified_support"] == 1


def test_continuous_replay_discards_responses_arriving_after_a_recorded_reset():
    trace = _trace(0, False)
    first = [event for event in trace["events"] if event["kind"] != "attack" or event["sequence"] <= 10]
    second = [dict(event, elapsed_nanos=event["elapsed_nanos"] + 1600 * MILLISECOND, segment="second")
              for event in first]
    trace.update(events=[*first, *second], duration_nanos=3500 * MILLISECOND)
    parts = _trace_episodes(trace, {})
    model = _high_score_model()
    fast = _continuous_metrics(model, parts, 1.0, None, 0)
    slow = _continuous_metrics(model, parts, 1.0, TransportProfile(1200 * MILLISECOND), 0)

    assert fast["connection_segments"] == 2
    assert (fast["scored_windows"], fast["false_alerts"]) == (10, 0)
    discarded = slow["continuous_replay_counts"]["responses_after_recorded_reset"]
    assert discarded > 0
    assert slow["transport"]["discarded_after_recorded_reset"] == discarded
    assert slow["transport"]["submitted_windows"] == sum(slow["transport"][key] for key in (
        "delivered_windows", "queue_rejections", "expired_in_queue", "expired_in_flight", "discarded_after_recorded_reset",
    ))


def test_quota_replay_tracks_votes_lost_with_the_same_scores():
    model = _high_score_model()
    parts = _trace_episodes(_trace(0, True), {})
    unlimited_profile = TransportProfile(response_ns=10 * MILLISECOND, batch_size=1, batch_wait_ns=0)
    limited_profile = TransportProfile(response_ns=10 * MILLISECOND, batch_size=1, batch_wait_ns=0, quota_samples=3)
    unlimited = _continuous_metrics(model, parts, 1.0, unlimited_profile, 0)
    limited = _continuous_metrics(model, parts, 1.0, limited_profile, 0)

    assert unlimited["eligible_attacks"] == limited["eligible_attacks"]
    assert unlimited["player_macro_recall_at_30s"] == 1
    assert limited["player_macro_recall_at_30s"] == 0
    assert unlimited["vote_eligibility_by_label"]["cheat"]["episodes_with_full_window"] == 1
    assert limited["vote_eligibility_by_label"]["cheat"]["episodes_with_full_window"] == 0
    transport = limited["transport"]
    assert transport["delivered_windows"] == limited["scored_windows"] == 3
    assert transport["http_429_responses"] == transport["quota_rejected_windows"] == 1
    assert transport["quota_pause_rejections"] == transport["submitted_windows"] - 4


def test_continuous_pacing_keeps_buffered_windows_original_deadlines_and_input_boundaries():
    trace = _trace(0, False)
    parts = _trace_episodes(trace, {"intervals": [{"start_ms": 0, "end_ms": 900, "label": "legit"},
                                                {"start_ms": 900, "end_ms": 2000, "label": "legit"}]})
    submitted = 1000 * MILLISECOND

    def select(stream: Episode) -> list[tuple[int, int]]:
        assert len(stream.windows) == 20
        return [(0, submitted), (1, submitted + 10 * MILLISECOND), (4, submitted + 10 * MILLISECOND)]

    model = _high_score_model()
    profile = TransportProfile(response_ns=20 * MILLISECOND, timeout_ns=410 * MILLISECOND,
                               batch_size=1, batch_wait_ns=0)
    replay = _prepare_continuous(model, parts, profile, 0, 0.0, select_submissions=select)
    report = _summarize_continuous(replay, model.thresholds, 1.0, confidence=True)
    transport = report["transport"]

    assert transport["available_windows"] == 20
    assert transport["skipped_by_pacing"] == 17
    assert transport["expired_in_queue"] == 2
    assert transport["delivered_windows"] == 1
    window = replay.connections[0].stream.windows[0]
    assert window.ready == 750 * MILLISECOND
    assert window.input_end == 750 * MILLISECOND
    assert replay.connections[0].times == [1030 * MILLISECOND]


def test_continuous_threshold_search_corrects_a_missed_false_alert_and_preserves_recall():
    intervals = [{"start_ms": 0, "end_ms": 800, "label": "legit"},
                 {"start_ms": 800, "end_ms": 2000, "label": "legit"}]
    parts = _trace_episodes(_trace(0, False), {"intervals": intervals})
    parts.extend(_trace_episodes(_trace(1, True), {}))
    model = replace(_high_score_model(), artifact={"kind": "logistic", "weights": [2.0, *([0.0] * 33)], "bias": 2.8})
    before = _continuous_metrics(model, parts, 1.0, None, 0)

    calibrated, region = _retune_continuous(model, _prepare_continuous(model, parts, None, 0, 0.0), 1.0)
    after = _continuous_metrics(calibrated, parts, 1.0, None, 0)

    assert before["false_alerts"] == 1
    assert region is not None
    assert calibrated.thresholds.cheat_like == region.cutoff
    assert calibrated.thresholds.cheat_like > model.thresholds.cheat_like
    assert after["false_alerts"] == 0
    assert after["player_macro_recall_at_30s"] == 1


def test_mean_threshold_search_visits_changes_to_support_without_a_new_vote():
    trace = _trace(0, True)
    trace["events"] = [event for event in trace["events"] if event["kind"] != "attack" or event["sequence"] <= 15]
    parts = _trace_episodes(trace, {"intervals": [{"start_ms": 0, "end_ms": 325, "label": "cheat"},
                                                {"start_ms": 325, "end_ms": 2000, "label": "legit"}]})
    model = _high_score_model()
    replay = _prepare_continuous(model, parts, None, 0, 0.0)
    connection, = replay.connections
    replay = replace(replay, connections=[replace(connection, scores=[0.6] + [0.9] * 9)])

    cutoff = _calibrated_vote_cutoff(replay, 0.0, mean_scores=True)

    assert cutoff == 0.6
    result = _continuous_vote_metrics(replay, model.thresholds, 0.0, cutoff, mean_scores=True, confidence=False)
    assert result["false_alerts"] == 0
    assert result["player_macro_recall_at_30s"] == 1


def test_calibration_band_keeps_its_false_alert_floor_and_tied_detection_boundary():
    parts = _episode(0, False) + _episode(1, True)
    model = _high_score_model()
    replay = _prepare_continuous(model, parts, None, 0, 0.0)
    normal, positive = replay.connections
    replay = replace(replay, connections=[replace(normal, scores=[0.4] * len(normal.scores)),
                                          replace(positive, scores=[0.8] * len(positive.scores))])

    region = _calibrated_vote_region(replay, 0.0)

    assert region is not None
    assert (region.cutoff, region.lower_exclusive, region.upper_inclusive) == (0.8, 0.4, 0.8)
    assert region.midpoint == pytest.approx(0.6)
    for cutoff in (region.midpoint, region.upper_inclusive):
        metrics = _continuous_vote_metrics(replay, model.thresholds, 0.0, cutoff, mean_scores=False, confidence=False)
        assert metrics["false_alerts"] == 0
        assert metrics["player_macro_recall_at_30s"] == 1
    lower = _continuous_vote_metrics(replay, model.thresholds, 0.0, region.lower_exclusive,
                                     mean_scores=False, confidence=False)
    assert lower["false_alerts"] > 0


def test_continuous_threshold_preserves_a_rare_type_when_lower_cutoff_resets_evidence_early():
    parts = _episode(0, False)
    for player in (1, 2, 3):
        parts.extend(replace(episode, cheat_type="common") for episode in _episode(player, True))
    rare_trace = _trace(4, True)
    rare_trace["events"] = [event for event in rare_trace["events"]
                            if event["kind"] != "attack" or event["sequence"] <= 23]
    parts.extend(_trace_episodes(rare_trace, {"intervals": [
        {"start_ms": 800, "end_ms": 2000, "label": "cheat", "cheat_type": "rare"},
    ]}))
    model = _high_score_model()
    prepared = _prepare_continuous(model, parts, None, 0, 0.0)
    normal, strong_common, weak_common_one, weak_common_two, rare = prepared.connections
    assert len(rare.scores) == 18 and rare.owners[:10] == [None] * 10
    replay = replace(prepared, connections=[
        replace(normal, scores=[0.2] * len(normal.scores)),
        replace(strong_common, scores=[0.9] * len(strong_common.scores)),
        replace(weak_common_one, scores=[0.6] * len(weak_common_one.scores)),
        replace(weak_common_two, scores=[0.6] * len(weak_common_two.scores)),
        replace(rare, scores=[0.6] * 10 + [0.9] * 8),
    ])

    low, high = [_continuous_vote_metrics(replay, model.thresholds, 0.0, cutoff, mean_scores=False,
                                          confidence=False) for cutoff in (0.6, 0.9)]
    assert low["false_alerts"] == high["false_alerts"] == 0
    assert low["player_macro_recall_at_30s"] == 0.75 and high["player_macro_recall_at_30s"] == 0.5
    assert low["cheat_types"]["rare"]["within_30s"] == 0 and high["cheat_types"]["rare"]["within_30s"] == 1
    assert high["cheat_type_balanced_recall_at_30s"] > low["cheat_type_balanced_recall_at_30s"]
    assert _calibrated_vote_cutoff(replay, 0.0) == 0.9


@pytest.mark.parametrize("mean, budget", [(False, 0.0), (False, 500_000.0), (True, 0.0), (True, 500_000.0)])
def test_continuous_cutoff_matches_exhaustive_replay_under_ties_and_delivery(mean, budget):
    model = _high_score_model()
    for seed in range(8):
        rng = Random(seed)
        episodes = []
        for player in range(3):
            trace = _trace(player, True)
            labels = [{"start_ms": 0, "end_ms": 550, "label": "legit"},
                      {"start_ms": 550, "end_ms": 900, "label": "cheat",
                       "cheat_type": "common" if player < 2 else "rare"},
                      {"start_ms": 1000, "end_ms": 2000, "label": "legit"}]
            episodes.extend(_trace_episodes(trace, {"intervals": labels}))
        profile = TransportProfile(response_ns=50 * MILLISECOND, batch_size=5)
        prepared = _prepare_continuous(model, episodes, profile, 850 * MILLISECOND, 1.5)
        connections = [replace(conn, scores=[rng.randint(3, 9) / 10 for _ in conn.scores])
                       for conn in prepared.connections]
        replay = replace(prepared, connections=connections)
        cutoffs = {1.0, *(score for conn in connections for score in conn.scores)}
        if mean:
            cutoffs.update(value for conn in connections for _, value in mean_score_limits(conn.scores))
        ranks = {}
        for cutoff in cutoffs:
            result = _continuous_vote_metrics(replay, model.thresholds, budget, cutoff,
                                              mean_scores=mean, confidence=False)
            if result["false_alerts_per_1000h"] <= budget:
                p95 = result["first_alert_seconds_p95"]
                ranks[cutoff] = (result["cheat_type_balanced_recall_at_30s"], -result["false_alerts"],
                                 -p95 if p95 is not None else -float("inf"))
        best = max(ranks.values())
        region = _calibrated_vote_region(replay, budget, mean_scores=mean)
        assert region is not None
        assert region.cutoff == max(cutoff for cutoff, rank in ranks.items() if rank == best)
        bands = []
        for upper, lower in zip(sorted(cutoffs), [0.0, *sorted(cutoffs)[:-1]], strict=True):
            if ranks.get(upper) != best:
                continue
            if bands and bands[-1][1] == lower:
                lower, _ = bands.pop()
            bands.append((lower, upper))
        assert (region.lower_exclusive, region.upper_inclusive) == max(bands, key=lambda bounds: (bounds[1] - bounds[0], bounds[1]))


def test_recorded_client_tick_order_is_optional_and_counted_for_delivered_windows():
    trace = _trace(0, False)
    for event in trace["events"]:
        if event["kind"] == "rotation" and event["sequence"] > 1:
            event["client_tick"] = 100 + event["sequence"] // 2
    episode, = _trace_episodes(trace, {})

    assert episode.windows[0].client_tick_gaps is None
    assert episode.windows[1].client_tick_gaps == (0, 1) * 5
    assert episode.windows[1].features[24:] == (50.0,) * 10

    metrics = _continuous_metrics(_high_score_model(), [episode], 1.0, None, 0)
    assert metrics["client_tick_windows_by_label"] == {"legit": 19, "cheat": 0}


def test_target_axis_recordings_accept_missing_yaw_and_reject_invalid_extents():
    pitch = {"error_degrees": -1.0, "margin_degrees": 0.0, "span_degrees": 12.0}
    geometry = {"look_dot": 0.8, "distance": 3.0, "position_radius": 0.3, "axes": {"pitch": pitch}}

    assert _target_geometry(geometry) == TargetGeometry(0.8, 3.0, 0.3, None, AngularAxis(-1.0, 0.0, 12.0))
    geometry["axes"]["yaw"] = {**pitch, "span_degrees": 361.0}
    with pytest.raises(ValueError, match="invalid replay target angular axis"):
        _target_geometry(geometry)


def test_replay_keeps_player_data_in_one_split_and_evaluates_alerts():
    episodes = [episode for player in range(6) for positive in (False, True)
                for episode in _episode(player, positive)]
    splits = split_episodes(episodes, 0)
    player_groups = [{episode.player for episode in split} for split in splits.values()]
    assert len(set.union(*player_groups)) == sum(map(len, player_groups))
    model, report = evaluate(splits, LogisticTrainer(), 34, 1.0)
    assert model.calibration_id
    assert report["test"]["normal_hours"] > 0
    assert report["test"]["scored_windows"] == report["test"]["eligible_attacks"]
    assert report["test"]["cheat_types"]["unspecified"]["episodes"] > 0
    evidence = report["test"]["false_alert_budget_evidence"]
    assert evidence["status"] != "upper_bound_within_budget"
    assert evidence["normal_hours_needed_with_zero_alerts"] > 2995
    assert report["test"]["independent_positive_groups"] == 2
    assert report["test"]["player_macro_recall_at_30s_lower_95"] < 1


def test_coverage_and_vote_count_reject_both_dense_reuse_and_sparse_errors():
    positives = VerdictLabel.CHEAT_LIKE
    normal = VerdictLabel.LEGIT_LIKE
    dense = list(range(23))
    sparse = list(range(0, 110, 11))
    assert not covered_alert_times([positives] * 10 + [normal] * 13, dense, dense, 33)
    assert not covered_alert_times([positives] * 3 + [normal] * 7, sparse, sparse, 33)
    assert covered_alert_times([positives] * 23, dense, dense, 33) == [22]
    assert covered_alert_times([positives] * 10, sparse, sparse, 33) == [99]


def test_rotation_coverage_replay_expires_old_evidence_and_preserves_sparse_votes():
    labels = [VerdictLabel.CHEAT_LIKE] * 13
    dense = list(range(13))
    assert covered_alert_times(labels, dense, dense, 22, reset_after_alert=False) == [11, 12]
    assert not covered_alert_times(labels, dense, dense, 22, attack_times=dense, max_vote_age_ns=9)
    sparse = [index * 11 for index in dense]
    assert covered_alert_times(labels, dense, sparse, 22, attack_times=dense, max_vote_age_ns=9) == [9]


def test_first_alert_boundaries_match_exhaustive_threshold_replay():
    rng = Random(42)
    for _ in range(30):
        anchors = [0]
        scores = [rng.choice((0.0, 0.2, 0.3, 0.7, 0.9, 1.0)) for _ in range(60)]
        for _ in scores[1:]:
            anchors.append(anchors[-1] + rng.choice((0, 1, 2, 5, 11, 17)))
        times = list(range(len(scores)))
        for coverage in (0, 22, 33, 44):
            candidates = []
            for cutoff in set(scores):
                labels = [VerdictLabel.CHEAT_LIKE if score >= cutoff else VerdictLabel.LEGIT_LIKE
                          for score in scores]
                alerts = covered_alert_times(labels, times, anchors, coverage) if coverage else _alert_times(labels, times)
                if alerts:
                    candidates.append(cutoff)
            assert first_alert_boundary(scores, anchors, coverage) == max(candidates, default=None)


def test_vote_age_uses_attack_times_when_responses_are_batched():
    attack_times = [50 * i for i in range(5)] + [1700 + 50 * i for i in range(10)]
    arrival_times = [1800] * 5 + [2000] * 5 + [2400] * 5
    labels = [VerdictLabel.CHEAT_LIKE] * len(attack_times)
    scores = [0.99] * 5 + [0.92] * 5 + [0.6] * 5

    assert _alert_times(labels, arrival_times) == [2000]
    assert _alert_times(labels, arrival_times, attack_times=attack_times, max_vote_age_ns=450) == [2400]
    assert first_alert_boundary(scores) == 0.92
    assert first_alert_boundary(scores, attack_times=attack_times, max_vote_age_ns=450) == 0.6
    assert first_alert_boundary(scores, attack_times=attack_times, max_vote_age_ns=449) is None


def _score_episode(name: str, label: str, length: int, stride: int) -> Episode:
    second = 1_000_000_000
    windows = tuple(Window(i * second, (i + 1) * second, (), i * stride) for i in range(length))
    return Episode(name, name, name, "segment", 0, (length + 1) * second, label, "fixture",
                   tuple(window.attack for window in windows), windows)


def test_attack_gap_uses_observed_attacks_to_bridge_missing_verdicts():
    observed = [100 * index for index in range(11)]
    scored = [at for at in observed if at != 400]
    eligible = regular_vote_ends(scored, observed, 1.5)

    assert eligible == {9}
    assert regular_vote_ends(scored, scored, 1.5) == set()
    assert regular_vote_ends([at * 5 for at in scored], [at * 5 for at in observed], 1.5) == eligible
    assert first_alert_boundary([0.8] * 10, eligible_vote_ends=eligible) == 0.8
    assert first_alert_boundary([0.8] * 10, eligible_vote_ends=set()) is None


def test_zero_alert_calibration_uses_rotation_boundary_between_sampled_thresholds():
    episodes = [_score_episode("dense", "legit", 10, 1), _score_episode("normal", "legit", 10, 11),
                _score_episode("cheat", "cheat", 10, 11)]
    distractions = [i / 1000 for i in range(101)] + [0.8 + i / 1000 for i in range(101)]
    episodes.extend(_score_episode(f"short-{i}", "legit", 1, 11) for i in range(len(distractions)))
    scores = [[0.98] * 10, [0.58] * 10, [0.61] * 10, *([score] for score in distractions)]
    grid = sorted({value for row in scores for value in row})
    assert 0.61 not in {grid[round(i * (len(grid) - 1) / 15)] for i in range(16)}
    model = TrainedModel("fixture", "dataset", "fixture", Thresholds(cheat_like=0.4, legit_like=0.1),
                         {"kind": "logistic", "weights": [0.0] * 34, "bias": 0.0}, 34)

    calibrated, report = _calibrate(model, episodes, scores, 1.0, rotation_coverage=33)

    assert calibrated.thresholds.cheat_like == 0.61
    assert report["threshold_search"] == "exact zero-alert boundary"
    assert report["calibration"]["false_alerts"] == 0
    assert report["calibration"]["player_macro_recall_at_30s"] == 1.0


def test_zero_alert_calibration_preserves_earliest_timely_alert():
    normal = _score_episode("normal", "legit", 10, 1)
    positive = _score_episode("cheat", "cheat", 21, 1)
    scores = [[0.5] * 10, [0.6] * 10 + [0.9] * 11]
    model = TrainedModel("fixture", "dataset", "fixture", Thresholds(cheat_like=0.9, legit_like=0.1),
                         {"kind": "logistic", "weights": [0.0] * 34, "bias": 0.0}, 34)

    calibrated, report = _calibrate(model, [normal, positive], scores, 1.0, rotation_coverage=0)

    assert calibrated.thresholds.cheat_like == 0.6
    assert report["calibration"]["false_alerts"] == 0
    assert report["calibration"]["first_alert_seconds_p50"] == 10.1
    assert report["calibration"]["player_macro_recall_at_30s"] == 1.0


def test_zero_alert_calibration_uses_the_same_age_limit_as_voting():
    normal = _score_episode("normal", "legit", 10, 1)
    positive = _score_episode("cheat", "cheat", 10, 1)
    dense = tuple(replace(window, attack=i * SECOND // 10, ready=i * SECOND // 10)
                  for i, window in enumerate(positive.windows))
    positive = replace(positive, attacks=tuple(window.attack for window in dense), windows=dense)
    model = TrainedModel("fixture", "dataset", "fixture", Thresholds(cheat_like=0.9, legit_like=0.1),
                         {"kind": "logistic", "weights": [0.0] * 34, "bias": 0.0}, 34)

    calibrated, report = _calibrate(model, [normal, positive], [[0.95] * 10, [0.8] * 10],
                                    1.0, rotation_coverage=0, max_vote_age_ns=SECOND)

    assert calibrated.thresholds.cheat_like == 0.8
    assert report["calibration_budget_met"]
    metrics = report["calibration"]
    assert metrics["false_alerts"] == 0
    assert metrics["player_macro_recall_at_30s"] == 1.0
    assert metrics["vote_eligibility_by_label"]["legit"] == {"episodes": 1, "episodes_with_full_window": 0}


def test_server_holdout_excludes_other_recordings_of_the_test_players():
    episodes = [replace(episode, server="development") for player in range(6)
                for positive in (False, True) for episode in _episode(player, positive)]
    test_normal = replace(_episode(0, False)[0], trace_id="holdout", match="holdout", server="holdout")
    splits = split_episodes([*episodes, test_normal], 0, "holdout")
    assert splits["test"] == [test_normal]
    assert all(episode.player != test_normal.player for part in ("train", "calibration") for episode in splits[part])


def test_joint_holdout_excludes_linked_target_players_and_cheat_types_from_development():
    target = replace(_episode(0, True)[0], server="holdout", cheat_type="unseen")
    target_normal = replace(_episode(1, False)[0], server="holdout", match="linked-match")
    target_other = replace(_episode(2, True)[0], server="holdout", cheat_type="known")
    target_type_elsewhere = replace(_episode(3, False)[0], server="development",
                                    trace_cheat_types=frozenset(("unseen",)))
    linked_to_type = replace(_episode(3, True)[0], server="development")
    linked_to_server = replace(_episode(4, True)[0], server="development", match="linked-match")
    development = [replace(episode, server="development", cheat_type="known") for player in range(5, 10)
                   for positive in (False, True) for episode in _episode(player, positive)]
    inputs = [target, target_normal, target_other, target_type_elsewhere, linked_to_type, linked_to_server, *development]

    splits = split_episodes(inputs, 0, "holdout", holdout_cheat_type="unseen")

    assert splits["test"] == [target, target_normal, target_other]
    assert {episode.trace_id for split in ("train", "calibration") for episode in splits[split]} == {
        episode.trace_id for episode in development
    }
    with pytest.raises(ValueError, match="on the held-out server"):
        split_episodes(inputs, 0, "holdout", holdout_cheat_type="missing-on-target")


def test_cheat_type_holdout_keeps_linked_players_and_matches_together():
    target = replace(_episode(0, True)[0], cheat_type="unseen", match="shared")
    linked_match = replace(_episode(1, False)[0], match="shared")
    linked_player = replace(_episode(1, True)[0], match="another", cheat_type="known")
    linked_again = replace(_episode(2, False)[0], match="another")
    development = [part for player in range(3, 7) for label in (False, True) for part in _episode(player, label)]
    normal_only = _episode(7, False)[0]
    cases = [target, linked_match, linked_player, linked_again, *development, normal_only]

    splits = split_episodes(cases, 61, holdout_cheat_type="unseen")

    assert splits["test"] == [target, linked_match, linked_player, linked_again, normal_only]
    for split in ("train", "calibration"):
        assert {episode.label for episode in splits[split]} == {"legit", "cheat"}
        assert {episode.player for episode in splits[split]}.isdisjoint({"0", "1", "2", "7"})
        assert all(episode.cheat_type != "unseen" for episode in splits[split])


def test_cheat_type_holdout_excludes_target_context_without_anchored_attacks():
    target = replace(_episode(0, True)[0], cheat_type="unseen")
    context = _trace_episodes(_trace(1, False), {"intervals": [
        {"start_ms": 0, "end_ms": 200, "label": "cheat", "cheat_type": "unseen"},
        {"start_ms": 200, "end_ms": 2000, "label": "legit"},
    ]})
    assert len(context) == 1 and context[0].label == "legit"
    development = [part for player in range(2, 6) for label in (False, True) for part in _episode(player, label)]

    splits = split_episodes([target, *context, *development], 19, holdout_cheat_type="unseen")

    assert splits["test"] == [target, *context]
    assert all(episode.player != "1" for split in ("train", "calibration") for episode in splits[split])


def test_group_partition_covers_rare_labels_in_small_folds():
    both = [_episode(index, False) + _episode(index, True) for index in range(5)]
    empty = [[replace(_score_episode(f"empty-{index}", "legit", 1, 1), windows=())] for index in range(395)]

    parts = _partition([*both, *empty], (1, 1, 1, 1, 396), 917)

    assert parts is not None
    assert all({episode.label for episode in part if episode.windows} == {"legit", "cheat"} for part in parts)
    assert [len({episode.player for episode in part}) for part in parts] == [1, 1, 1, 1, 396]


def test_recall_and_coverage_are_reported_per_cheat_type_and_player():
    first = replace(_score_episode("first", "cheat", 10, 1), cheat_type="unseen")
    repeated = replace(_score_episode("repeat", "cheat", 10, 1), cheat_type="unseen", player=first.player)
    second = replace(_score_episode("second", "cheat", 10, 1), cheat_type="unseen")
    known = replace(_score_episode("other", "cheat", 10, 1), cheat_type="known")
    parts = [first, repeated, second, known]
    scores = [[0.9] * 10, [0.5] * 10, [0.9] * 10, [0.2] * 10]
    report = _summarize(parts, scores, Thresholds(cheat_like=0.8, legit_like=0.3), confidence=True)

    cohort = report["cheat_types"]["unseen"]
    assert cohort["episodes"] == 3 and cohort["within_30s"] == 2
    assert cohort["players"] == cohort["independent_positive_groups"] == 2
    assert cohort["player_macro_recall_at_30s"] == 0.75
    assert cohort["eligible_attacks"] == cohort["scored_windows"] == 30
    assert cohort["decisive_windows"] == 20
    assert cohort["player_macro_recall_at_30s_lower_95"] < 0.75
    assert report["cheat_types"]["known"]["player_macro_recall_at_30s"] == 0


def test_inner_validation_prefers_server_disjoint_folds_when_supported():
    episodes = [replace(episode, server=f"server-{player % 3}") for player in range(9)
                for positive in (False, True) for episode in _episode(player, positive)]
    _, selection = select_architecture(episodes, architecture_candidates()[:1], 0, 1.0)
    assert selection["grouping"] == "server, player and match"
    server_by_trace = {episode.trace_id: episode.server for episode in episodes}
    servers = [{server_by_trace[trace] for trace in fold} for fold in selection["validation_groups"]]
    assert len(set.union(*servers)) == sum(map(len, servers))


def test_architecture_selection_balances_cheat_types_under_the_same_alert_budget():
    class PilotTrainer:
        def __init__(self, name, column):
            self.name = name
            self.column = column

        def fit(self, features, labels):
            weights = [0.0] * len(features[0])
            weights[self.column] = 12.0
            return _LogisticPredictor(weights, -6.0)

    episodes = []
    for server in range(3):
        for index in range(7):
            for positive in (False, True):
                base = _episode(server * 7 + index, positive)[0]
                values = (float(positive and index < 6), float(positive and (index < 4 or index == 6)))
                windows = tuple(replace(window, features=(*values, *(0.0,) * 32)) for window in base.windows)
                episodes.append(replace(base, server=f"server-{server}", windows=windows,
                                        cheat_type="rare" if index == 6 else "common"))
    candidates = [Candidate("majority", 34, PilotTrainer("majority", 0)),
                  Candidate("balanced", 34, PilotTrainer("balanced", 1))]

    selected, report = select_architecture(episodes, candidates, seed=0, budget=1.0)

    assert selected.name == "balanced"
    assert report["selection_recall_metric"] == "cheat_type_balanced_recall_at_30s"
    majority, balanced = (report["candidates"][name] for name in ("majority", "balanced"))
    assert majority["budget_met_in_every_fold"] and balanced["budget_met_in_every_fold"]
    assert majority["mean_recall_at_30s"] == pytest.approx(6 / 7)
    assert balanced["mean_recall_at_30s"] == pytest.approx(5 / 7)
    assert majority["cheat_type_balanced_recall_at_30s"] == 0.5
    assert balanced["cheat_type_balanced_recall_at_30s"] == pytest.approx(5 / 6)
    assert balanced["cheat_types"]["rare"] == {"players": 3, "player_macro_recall_at_30s": 1.0}


def test_paired_comparison_groups_recordings_and_counts_missed_episodes_in_delay():
    positive = [replace(_episode(index, True)[0], player=player, match=match)
                for index, player, match in ((0, "one", "a"), (1, "one", "a"), (2, "two", "b"))]
    normal = [replace(_episode(index, False)[0], match=match) for index, match in ((3, "a"), (4, "b"))]
    episodes = positive + normal
    starts = [part.attacks[0] for part in positive]
    baseline = [[starts[0] + 10 * SECOND], [], [starts[2] + 26 * SECOND],
                [SECOND, 2 * SECOND, 7 * SECOND], []]
    candidate = [[starts[0] + 7 * SECOND], [starts[1] + 20 * SECOND], [starts[2] + 28 * SECOND],
                 [SECOND], [SECOND, 2 * SECOND]]

    report = _paired_comparison(episodes, baseline, candidate, seed=3)

    assert report["independent_groups"] == 2
    assert report["positive_players"] == 2
    assert report["shared_detections_within_30s"] == 2
    deltas = report["deltas"]
    assert deltas["player_macro_recall_at_30s"]["delta"] == pytest.approx(0.25)
    assert deltas["restricted_mean_delay_at_30s"]["delta"] == pytest.approx(-2.25)
    assert deltas["shared_detection_p95_seconds"]["delta"] == pytest.approx(1.75)
    assert deltas["false_alerts_per_1000h"]["delta"] == 0
    assert deltas["false_alerts_per_1000h"]["interval_95"]["lower"] < 0
    assert deltas["false_alerts_per_1000h"]["interval_95"]["upper"] > 0
    assert report == _paired_comparison(episodes, baseline, candidate, seed=3)

    one_player = _paired_comparison(episodes[:2], baseline[:2], candidate[:2], seed=3)
    assert one_player["deltas"]["player_macro_recall_at_30s"]["delta"] == pytest.approx(0.5)
    assert one_player["deltas"]["player_macro_recall_at_30s"]["interval_95"] is None

    same_alerts = _paired_comparison(episodes, baseline, baseline, seed=3)
    assert same_alerts["deltas"]["false_alerts_per_1000h"]["status"] == "no_observed_bootstrap_variation"
    assert same_alerts["deltas"]["false_alerts_per_1000h"]["interval_95"] is None


def test_target_type_comparison_preserves_dependencies_through_other_positive_episodes():
    first = replace(_episode(0, True)[0], cheat_type="target", match="bridge")
    other = replace(_episode(1, True)[0], cheat_type="known", match="bridge")
    second = replace(_episode(1, True)[0], trace_id="target-second", cheat_type="target", match="other")
    normal = _episode(2, False)[0]
    episodes = [first, other, second, normal]
    onset = first.attacks[0]
    before = [[], [onset], [], []]
    after = [[onset], [], [onset], [normal.attacks[0]]]

    report = _paired_comparison(episodes, before, after, seed=1, cheat_type="target")

    assert report["positive_players"] == 2
    assert report["deltas"]["player_macro_recall_at_30s"]["delta"] == 1.0
    assert report["deltas"]["player_macro_recall_at_30s"]["independent_groups"] == 1
    assert report["deltas"]["false_alerts_per_1000h"]["delta"] > 0.0


def _write_replay_manifest(directory, name, recordings):
    entries = []
    for index, (trace, entry) in enumerate(recordings):
        capture = directory / f"{name}-{index}.json"
        capture.write_text(json.dumps(trace), encoding="utf-8")
        entries.append({"path": capture.name, **entry})
    manifest = directory / f"{name}.json"
    manifest.write_text(json.dumps({"recordings": entries}), encoding="utf-8")
    return manifest


def test_frozen_replay_scores_exact_artifacts_without_fitting_or_calibration(tmp_path, monkeypatch):
    from app import replay

    candidate = _high_score_model()
    baseline = replace(candidate, model_id="stricter", thresholds=Thresholds(cheat_like=0.99, legit_like=0.2))
    candidate_path = tmp_path / "candidate.json"
    baseline_path = tmp_path / "baseline.json"
    candidate_path.write_bytes(artifact_bytes(candidate))
    baseline_path.write_bytes(artifact_bytes(baseline))
    manifest = _write_replay_manifest(tmp_path, "evaluation", [
        (_trace(0, False), {"server_id": "server-a"}),
        (_trace(1, True), {"server_id": "server-b", "cheat_type": "target"}),
    ])
    reference = _trace(90, False)
    reference["events"][0]["delta_yaw"] = -5.0
    reference_manifest = _write_replay_manifest(tmp_path, "reference", [(reference, {})])
    output = tmp_path / "output"

    def unexpected(*args, **kwargs):
        pytest.fail("frozen evaluation called model selection, fitting, or calibration")

    monkeypatch.setattr(replay, "select_architecture", unexpected)
    monkeypatch.setattr(replay, "_fit_replay_candidate", unexpected)
    monkeypatch.setattr(replay, "_calibrate", unexpected)
    monkeypatch.setattr("sys.argv", ["replay", "--manifest", str(manifest), "--out", str(output),
                                    "--frozen-model", str(candidate_path), "--frozen-baseline", str(baseline_path),
                                    "--reference-manifest", str(reference_manifest), "--inference-rtt-ms", "20"])
    replay.main()

    assert sorted(path.name for path in output.iterdir()) == ["frozen-report.json"]
    report = json.loads((output / "frozen-report.json").read_bytes())
    assert report["capture_independence"]["status"] == "disjoint_from_supplied_references"
    assert report["capture_independence"]["reference_manifests"][0]["recordings"] == 1
    assert report["servers"] == ["server-a", "server-b"]
    assert report["candidate"]["artifact_sha256"] == hashlib.sha256(artifact_bytes(candidate)).hexdigest()
    assert report["candidate"]["thresholds"] == candidate.thresholds.model_dump()
    assert report["baseline"]["thresholds"] == baseline.thresholds.model_dump()
    assert report["candidate"]["test"]["player_macro_recall_at_30s"] == 1.0
    assert report["candidate"]["test"]["false_alerts"] == 1
    assert report["baseline"]["test"]["false_alerts"] == 0
    assert report["paired_test_comparison"]["deltas"]["player_macro_recall_at_30s"]["delta"] == 1.0


@pytest.mark.parametrize("overlap", ["capture", "player", "match", "source_id", "rotation and attack stream"])
def test_frozen_replay_audits_reference_overlap_even_after_reexport(tmp_path, overlap):
    original = _trace(0, False)
    reference = _write_replay_manifest(tmp_path, "reference", [
        (original, {"match_id": "training-match", "source_id": "training-source"}),
    ])
    candidate = _trace(1, True)
    entry = {"match_id": "evaluation-match", "source_id": "evaluation-source"}
    if overlap == "capture":
        candidate["session_id"] = original["session_id"]
    elif overlap == "player":
        candidate["player_key"] = original["player_key"]
    elif overlap == "match":
        entry["match_id"] = "training-match"
    elif overlap == "source_id":
        entry["source_id"] = "training-source"
    else:
        candidate["events"] = [dict(event, segment="reexport", elapsed_nanos=event["elapsed_nanos"] + MILLISECOND)
                               for event in original["events"]]

    with pytest.raises(ValueError, match=f"overlaps reference capture .* by {overlap}"):
        _audit_frozen_captures([_capture_identity(candidate, entry)], [reference])


def test_frozen_replay_rejects_two_copies_of_the_same_evaluation_stream():
    trace = _trace(0, False)
    copy = {**trace, "session_id": "second", "player_key": "different"}
    separate = _capture_identity(copy, {"match_id": "different-match"})
    with pytest.raises(ValueError, match="share a rotation and attack stream"):
        _audit_frozen_captures([_capture_identity(trace, {}), separate], [])


def test_manifest_source_id_groups_clips_across_player_aliases():
    regular = _trace_episodes(_trace(0, False), {"source_id": "long-recording"})
    trimmed = _trace_episodes(_trace(1, True), {"source_id": "long-recording"})
    unrelated = _trace_episodes(_trace(2, False), {})

    assert _groups([*regular, *trimmed, *unrelated]) == [[*regular, *trimmed], unrelated]


def test_detected_matches_join_capture_groups_without_splitting_the_rotation_stream():
    trace = _trace(10, False)
    baseline, = _trace_episodes(trace, {})
    for event in trace["events"]:
        if event["kind"] == "attack":
            event["match_id"] = "match-one" if event["sequence"] < 16 else "match-two"
    first = _trace(11, False)
    second = _trace(12, True)
    next(event for event in first["events"] if event["kind"] == "attack")["match_id"] = "match-one"
    next(event for event in second["events"] if event["kind"] == "attack")["match_id"] = "match-two"

    multi, = _trace_episodes(trace, {})
    one, = _trace_episodes(first, {})
    two, = _trace_episodes(second, {})

    assert multi.match == multi.trace_id
    assert multi.match_ids == ("match-one", "match-two")
    assert (one.match, two.match) == ("match-one", "match-two")
    assert _groups([one, multi, two]) == [[one, multi, two]]
    assert multi.connection == baseline.connection
    assert multi.windows == baseline.windows


def test_frozen_reference_audit_checks_all_detected_matches_with_explicit_manifest_identity(tmp_path):
    reference = _trace(10, False)
    attacks = [event for event in reference["events"] if event["kind"] == "attack"]
    attacks[0]["match_id"] = "other-match"
    attacks[-1]["match_id"] = "shared-match"
    manifest = _write_replay_manifest(tmp_path, "reference", [(reference, {"match_id": "manual", "match_ids": []})])
    test = _trace(11, True)
    next(event for event in test["events"] if event["kind"] == "attack")["match_id"] = "shared-match"
    identity = _capture_identity(test, {"match_id": "separate"})

    with pytest.raises(ValueError, match="overlaps reference capture .* by match"):
        _audit_frozen_captures([identity], [manifest])


@pytest.mark.parametrize("match_id", [None, True, 42, "", " \t"])
def test_invalid_detected_match_id_is_rejected_even_for_pending_recordings(match_id):
    trace = _trace(10, False)
    next(event for event in trace["events"] if event["kind"] == "attack")["match_id"] = match_id

    with pytest.raises(ValueError, match="recording match_id must be a non-empty string"):
        _trace_episodes(trace, {"intervals": []})


def test_chronological_replay_combines_time_server_and_family_holdouts(tmp_path, monkeypatch):
    from app import replay

    earlier = {"server_id": "development", "recorded_at": "2026-11-28T10:00:00Z", "cheat_type": "known"}
    later = {"server_id": "target", "recorded_at": "2026-11-28T19:00:00+08:00", "cheat_type": "new"}
    recordings = [(_trace(player, label), earlier) for player in range(4) for label in (False, True)]
    later_player = _trace(3, False)
    later_player["session_id"] = "future-player-3"
    recordings.extend([
        (later_player, later),
        (_trace(20, True), later),
        (_trace(21, True), {**earlier, "cheat_type": "new"}),
        (_trace(22, False), {**earlier, "recorded_at": "2026-11-28T10:59:59Z"}),
        (_trace(23, False), {**earlier, "recorded_at": None}),
        (_trace(24, True), {**later, "server_id": "different-server"}),
    ])
    manifest = _write_replay_manifest(tmp_path, "chronological", recordings)
    output = tmp_path / "output"
    candidates = architecture_candidates()[:1]
    monkeypatch.setattr(replay, "architecture_candidates", lambda: candidates)
    monkeypatch.setattr("sys.argv", ["replay", "--manifest", str(manifest), "--out", str(output),
                                    "--holdout-since", "2026-11-28T11:00:00Z", "--holdout-server", "target",
                                    "--holdout-cheat-type", "new"])
    replay.main()

    report = json.loads((output / "report.json").read_bytes())
    splits = report["splits"]
    assert set(splits["train"] + splits["calibration"]) == {f"{player}-{label}"
                                                            for player in range(3) for label in (False, True)}
    assert splits["test"] == ["20-True", "future-player-3"]
    assert report["holdout_since"] == "2026-11-28T11:00:00Z"
    assert report["episodes_without_recorded_at"] == 1
    assert report["episodes_from_recordings_crossing_cutoff"] == 1


def test_timestamp_requires_an_explicit_zone_and_preserves_subsecond_precision():
    with pytest.raises(ValueError, match="time zone"):
        _timestamp_ns("2026-11-28T11:00:00")
    utc = _timestamp_ns("2026-11-28T11:00:00.000001Z")
    assert _timestamp_ns("2026-11-28T19:00:00.000001+08:00") == utc
    assert utc - _timestamp_ns("2026-11-28T11:00:00Z") == 1000


def test_replay_only_scores_the_selected_architecture_on_final_test(tmp_path, monkeypatch):
    from app import replay

    entries = []
    for player in range(10):
        for positive in (False, True):
            trace = _trace(player, positive)
            path = tmp_path / f"{trace['session_id']}.json"
            path.write_text(json.dumps(trace), encoding="utf-8")
            entries.append({"path": path.name})
    manifest = tmp_path / "manifest.json"
    manifest.write_text(json.dumps({"recordings": entries}), encoding="utf-8")
    output = tmp_path / "output"
    monkeypatch.setattr(replay, "architecture_candidates", lambda: architecture_candidates()[:3])
    monkeypatch.setattr("sys.argv", ["replay", "--manifest", str(manifest), "--out", str(output)])
    replay.main()
    report = json.loads((output / "report.json").read_text(encoding="utf-8"))

    selected = report["selected_architecture"]
    assert report["model_selection"]["evaluation_scope"] == "continuous connections"
    validation = {trace for fold in report["model_selection"]["validation_groups"] for trace in fold}
    assert report["model_selection"]["candidates"]
    assert validation.isdisjoint(report["splits"]["test"])
    assert validation.isdisjoint(report["splits"]["calibration"])
    assert [name for name, result in report["runs"].items() if "test" in result] == [selected]
    run = report["runs"][selected]
    assert run["evaluation_scope"] == "continuous connections"
    assert run["test"]["scored_windows"] == run["labelled_intervals"]["test"]["scored_windows"]
    assert run["test"]["connection_segments"] == len(report["splits"]["test"])
    published_artifact = (output / "selected-model.json").read_bytes()
    assert published_artifact == (output / f"{selected}.json").read_bytes()

    baseline = next(name for name in report["runs"] if name != selected)
    monkeypatch.setattr("sys.argv", ["replay", "--manifest", str(manifest), "--out", str(output),
                                    "--baseline-architecture", baseline])
    replay.main()
    paired = json.loads((output / "report.json").read_text(encoding="utf-8"))
    assert paired["splits"] == report["splits"]
    assert {name for name, result in paired["runs"].items() if "test" in result} == {selected, baseline}
    assert paired["runs"][selected]["test"] == run["test"]
    comparison = paired["paired_test_comparison"]
    assert (comparison["baseline_architecture"], comparison["candidate_architecture"]) == (baseline, selected)
    assert comparison["deltas"]["player_macro_recall_at_30s"]["delta"] == pytest.approx(
        paired["runs"][selected]["test"]["player_macro_recall_at_30s"]
        - paired["runs"][baseline]["test"]["player_macro_recall_at_30s"],
    )
    assert comparison["deltas"]["restricted_mean_delay_at_30s"]["delta"] == pytest.approx(
        paired["runs"][selected]["test"]["restricted_mean_delay_at_30s"]
        - paired["runs"][baseline]["test"]["restricted_mean_delay_at_30s"],
    )
    assert (output / "selected-model.json").read_bytes() == published_artifact

    monkeypatch.setattr("sys.argv", ["replay", "--manifest", str(manifest), "--out", str(output), "--compare-evidence"])
    replay.main()
    research = json.loads((output / "report.json").read_text(encoding="utf-8"))
    assert research["selected_architecture"] == selected
    assert set(research["evidence_study"]["selection"]["candidates"]) == {
        "existing-votes", "rotations-22", "rotations-33", "rotations-44",
        f"attack-gap-ratio-{ATTACK_GAP_STUDY_RATIO}",
        *(f"vote-age-{age}-ms" for age in VOTE_AGE_STUDY_MS),
    }
    assert (output / "selected-model.json").read_bytes() == published_artifact

    monkeypatch.setattr("sys.argv", ["replay", "--manifest", str(manifest), "--out", str(output),
                                    "--max-vote-age-ms", "200"])
    replay.main()
    timed = json.loads((output / "report.json").read_text(encoding="utf-8"))
    assert timed["max_vote_age_ms"] == 200
    counts = timed["runs"][timed["selected_architecture"]]["test"]["vote_eligibility_by_label"]
    assert counts["cheat"]["episodes"] > 0
    assert counts["cheat"]["episodes_with_full_window"] == 0

    monkeypatch.setattr("sys.argv", ["replay", "--manifest", str(manifest), "--out", str(output),
                                    "--inference-rtt-ms", "2000", "--inference-batch-size", "16",
                                    "--inference-batch-wait-ms", "0", "--inference-quota-samples", "3",
                                    "--inference-quota-window-seconds", "2",
                                    "--max-vote-age-ms", "1500"])
    replay.main()
    loaded = json.loads((output / "report.json").read_text(encoding="utf-8"))
    test = loaded["runs"][loaded["selected_architecture"]]["test"]
    assert loaded["transport_profile"]["scope"] == "per recorded connection segment"
    assert loaded["transport_profile"]["batch_size"] == 16
    assert loaded["transport_profile"]["batch_wait_ms"] == 0
    assert loaded["transport_profile"]["quota_samples"] == 3
    assert loaded["transport_profile"]["quota_window_seconds"] == 2
    assert test["eligible_attacks"] > 0
    assert test["scored_windows"] == 0
    assert test["player_macro_recall_at_30s"] == 0
    assert test["vote_eligibility_by_label"]["cheat"]["episodes_with_full_window"] == 0
    transport = test["transport"]
    assert transport["expired_in_flight"] > 0
    assert transport["http_429_responses"] == transport["quota_pause_rejections"] == 0
    assert sum(transport[key] for key in ("queue_rejections", "expired_in_queue", "expired_in_flight")) == \
        transport["submitted_windows"]


def test_budgeted_evidence_cli_uses_a_frozen_threshold_on_the_same_heldout_server(tmp_path, monkeypatch):
    from app import replay

    entries = []
    for player in range(10):
        server = "heldout" if player >= 8 else "development"
        for positive in (False, True):
            trace = _trace(player, positive)
            sign = 1 if positive else -1
            events = []
            for index in range(1, 246):
                frame = dict(segment="connection", elapsed_nanos=index * 50 * MILLISECOND, sequence=index)
                events.append(dict(frame, kind="rotation", delta_yaw=sign * (index % 11 + 1), delta_pitch=-sign))
                if 6 <= index <= 240:
                    events.append(dict(frame, kind="attack"))
            trace.update(events=events, duration_nanos=13 * SECOND)
            path = tmp_path / f"{trace['session_id']}.json"
            path.write_text(json.dumps(trace), encoding="utf-8")
            entries.append({"path": path.name, "server_id": server})
    manifest = tmp_path / "manifest.json"
    manifest.write_text(json.dumps({"recordings": entries}), encoding="utf-8")
    output = tmp_path / "output"
    temporal = next(candidate for candidate in architecture_candidates() if candidate.name == "v2-temporal-logistic")
    monkeypatch.setattr(replay, "architecture_candidates", lambda: [temporal])
    arguments = ["replay", "--manifest", str(manifest), "--out", str(output), "--holdout-server", "heldout",
                 "--compare-budgeted-evidence", "--inference-rtt-ms", "65", "--inference-batch-wait-ms", "25"]
    monkeypatch.setattr("sys.argv", arguments)
    replay.main()
    report_path = output / "report.json"
    report = json.loads(report_path.read_text(encoding="utf-8"))
    study = report["budgeted_evidence_study"]
    assert report["splits"]["test"] == ["8-False", "8-True", "9-False", "9-True"]
    assert study["evaluation_scope"] == "continuous connections"
    assert study["transport_profile"]["response_ms"] == 65
    assert study["window_budget_interval_ms"] == 700
    policies = study["policies"]
    assert set(policies) == {f"{mode}_{rule}" for mode in ("all", "spaced", "prioritized")
                            for rule in ("eight_of_ten", "mean")}
    for policy in policies.values():
        assert policy["alerts_enabled"]
        assert policy["calibration_budget_met"]
        band = policy["optimal_cutoff_band"]
        assert band["highest_cutoff"] == policy["vote_threshold"]
        assert band["lower_exclusive"] < band["midpoint"] <= band["upper_inclusive"]
        assert policy["test"]["cheat_players"] == 2
        assert policy["test"]["false_alerts"] == 0
        assert policy["test"]["player_macro_recall_at_30s"] == 1
    full = policies["all_eight_of_ten"]["test"]["transport"]
    spaced = policies["spaced_eight_of_ten"]["test"]["transport"]
    prioritized = policies["prioritized_mean"]["test"]["transport"]
    assert full["available_windows"] == spaced["available_windows"] == prioritized["available_windows"]
    assert 0 < prioritized["submitted_windows"] <= spaced["submitted_windows"] < full["submitted_windows"]
    assert prioritized["skipped_by_pacing"] + prioritized["submitted_windows"] == full["available_windows"]
    assert policies["prioritized_mean"]["test"]["window_delivery_ms_p95"] > 65

    path = tmp_path / "8-True.json"
    heldout = json.loads(path.read_text(encoding="utf-8"))
    heldout["events"] = [dict(event, delta_pitch=1) if event["kind"] == "rotation" else event
                         for event in heldout["events"]]
    path.write_text(json.dumps(heldout), encoding="utf-8")
    replay.main()
    alternate = json.loads(report_path.read_text(encoding="utf-8"))["budgeted_evidence_study"]
    assert alternate["cloud_model_id"] == study["cloud_model_id"]
    assert alternate["local_score_threshold"] == study["local_score_threshold"]
    for name, policy in alternate["policies"].items():
        assert policy["vote_threshold"] == policies[name]["vote_threshold"]
        assert policy["optimal_cutoff_band"] == policies[name]["optimal_cutoff_band"]
        assert policy["test"]["player_macro_recall_at_30s"] == 0.5


def test_budgeted_study_reports_when_calibration_cannot_form_normal_votes():
    splits = {name: [*_episode(index, False), *_episode(index, True)]
              for index, name in enumerate(("train", "calibration", "test"))}
    profile = TransportProfile(response_ns=0, batch_size=1, batch_wait_ns=0, quota_samples=3)

    study = _budgeted_evidence_study(splits, profile, 1.0, 0)

    for policy in study["policies"].values():
        assert policy["calibration_status"] == "no_normal_vote_windows"
        assert not policy["alerts_enabled"]
        assert policy["vote_threshold"] is None
        assert not policy["calibration_budget_met"]
        assert policy["test"]["cheat_players"] == 1
