"""Replay labelled plugin traces on player- and match-disjoint data.

Run with python -m app.replay --manifest manifest.json --out evaluation.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import random
import sqlite3
import struct
from bisect import bisect_left, bisect_right
from collections import Counter, defaultdict, deque
from contextlib import closing
from dataclasses import dataclass, field, replace
from datetime import datetime, timezone
from itertools import accumulate, pairwise
from pathlib import Path
from statistics import fmean, median, quantiles, stdev
from typing import Callable, Iterable, Mapping, Sequence

from app.dataset import CHEAT, LEGIT, Dataset, LabelledSample, make_dataset
from app.deployments import Deployments, read_artifact
from app.evidence import (
    CHEAT_VOTES, ROTATIONS_PER_WINDOW, VOTE_WINDOW, alert_score_limits, covered_alert_times, first_alert_boundary,
    fits_vote_age, mean_score_limits, regular_vote_ends, threshold_alert_ends,
)
from app.model import Scorer, classify, score_batch
from app.quota import DEFAULT_QUOTA_WINDOW_SECONDS
from app.replay_pacing import GATE_PERCENTILE, INTERVAL_NS, MAX_BUFFER_NS, PHASES_NS, budgeted_submissions, gate_threshold
from app.replay_transport import DEFAULT_BATCH_WAIT_NS, MILLISECOND, Delivery, TransportProfile, simulate_delivery
from app.schemas import FEATURE_DIMENSIONS, V2_FEATURE_DIMENSIONS, Thresholds, VerdictLabel
from app.train import (
    AmplitudeRegularizedTrainer, MotionTrainer, Predictor, TemporalShapeTrainer, Trainer, TrainedModel,
    WeightedLogisticTrainer, artifact_bytes, available_trainers, player_weights, predictor_from_artifact,
    train_model, with_thresholds,
)

SECOND = 1_000_000_000
COMBAT_ACTIVITY_NS = 5 * SECOND
RADIUS = (ROTATIONS_PER_WINDOW - 1) // 2
PARTS = ("train", "calibration", "test")
VOTE_AGE_STUDY_MS = (1000, 1500, 2000, 3000, 5000)
ATTACK_GAP_STUDY_RATIO = 1.5
UNIX_EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)


@dataclass(frozen=True)
class AngularAxis:
    error_degrees: float
    margin_degrees: float
    span_degrees: float


@dataclass(frozen=True)
class TargetGeometry:
    look_dot: float
    distance: float
    position_radius: float | None
    yaw: AngularAxis | None = None
    pitch: AngularAxis | None = None


@dataclass(frozen=True)
class Window:
    attack: int
    ready: int
    features: tuple[float, ...]
    anchor: int | None = None
    target_geometry: TargetGeometry | None = None
    first_rotation: int | None = None
    last_input: int | None = None
    client_tick_gaps: tuple[int, ...] | None = None

    @property
    def input_end(self) -> int:
        return self.ready if self.last_input is None else self.last_input


@dataclass(frozen=True)
class RecordedConnection:
    # Recorded attack times include multiple attacks at the same rotation sequence.
    attacks: tuple[int, ...]
    windows: tuple[Window, ...]
    normal_spans: tuple[tuple[int, int], ...]
    next_segment_at: int | None = None


@dataclass(frozen=True)
class Episode:
    trace_id: str
    player: str
    match: str
    segment: str
    start: int
    end: int
    label: str
    cheat_type: str
    attacks: tuple[int, ...]
    windows: tuple[Window, ...]
    server: str | None = None
    delivery: Delivery | None = None
    connection: RecordedConnection | None = None
    trace_cheat_types: frozenset[str] = frozenset()
    source_id: str | None = None
    recorded_ns: tuple[int, int] | None = None
    match_ids: tuple[str, ...] = ()


@dataclass(frozen=True)
class CaptureIdentity:
    capture_id: str
    player: str
    match: str
    source_id: str | None
    input_sha256: str | None
    match_ids: tuple[str, ...] = ()

    def keys(self) -> Iterable[tuple[str, str]]:
        yield "capture", self.capture_id
        yield "player", self.player
        for match_id in dict.fromkeys((self.match, *self.match_ids)):
            yield "match", match_id
        if self.source_id is not None:
            yield "source_id", self.source_id
        if self.input_sha256 is not None:
            yield "rotation and attack stream", self.input_sha256


@dataclass(frozen=True)
class Candidate:
    name: str
    width: int
    trainer: Trainer
    rotation_coverage: int = 0
    max_vote_age_ns: int = 0
    max_attack_gap_ratio: float = 0.0
    training_rotation_weight: float = 0.0
    training_family_balance: bool = False


@dataclass(frozen=True)
class ScoredConnection:
    stream: Episode
    scores: list[float]
    times: list[int]
    owners: list[int | None]
    attack_times: Sequence[int]
    eligible_vote_ends: set[int] | None


@dataclass(frozen=True)
class ContinuousReplay:
    parts: list[Episode]
    connections: list[ScoredConnection]
    scores_by_part: list[list[float]]
    times_by_part: list[list[int]]
    counts: Counter
    transport: Counter
    max_vote_age_ns: int
    vote_eligible_parts: set[int] | None


def _features(frames: list[dict]) -> tuple[float, ...]:
    # The plugin stores frame deltas as Java floats and widens them during normalization.
    yaw = [_float32(frame["delta_yaw"]) for frame in frames]
    pitch = [_float32(frame["delta_pitch"]) for frame in frames]
    peaks = [max(map(abs, yaw)), max(map(abs, pitch))]
    yaw_scale, pitch_scale = (max(peak, 1e-6) for peak in peaks)
    values = [value for x, y in zip(yaw, pitch, strict=True) for value in (x / yaw_scale, y / pitch_scale)]
    intervals = [
        (right["elapsed_nanos"] - left["elapsed_nanos"]) / 1e6
        for left, right in zip(frames, frames[1:])
    ]
    return tuple(values + peaks + intervals)


def _float32(value: float) -> float:
    return struct.unpack("<f", struct.pack("<f", value))[0]


def _angular_axis(raw: dict, max_span: float) -> AngularAxis:
    if not isinstance(raw, dict):
        raise ValueError("invalid replay target angular axis")
    error, margin, span = (raw.get(key) for key in ("error_degrees", "margin_degrees", "span_degrees"))
    if not (all(type(value) in (int, float) for value in (error, margin, span))
            and -180.0 <= error <= 180.0 and 0.0 <= margin <= 180.0 and 0.0 <= span <= max_span):
        raise ValueError("invalid replay target angular axis")
    return AngularAxis(error, margin, span)


def _target_geometry(raw: dict | None) -> TargetGeometry | None:
    if raw is None:
        return None
    dot, distance, radius = raw["look_dot"], raw["distance"], raw.get("position_radius")
    if not (math.isfinite(dot) and -1 <= dot <= 1 and math.isfinite(distance) and distance > 0
            and (radius is None or math.isfinite(radius) and radius >= 0)):
        raise ValueError("invalid replay target geometry")
    axes = raw.get("axes")
    if axes is None:
        return TargetGeometry(dot, distance, radius)
    if not isinstance(axes, dict):
        raise ValueError("invalid replay target angular axes")
    yaw_axis = axes.get("yaw")
    yaw = _angular_axis(yaw_axis, 360.0) if yaw_axis is not None else None
    return TargetGeometry(dot, distance, radius, yaw, _angular_axis(axes.get("pitch"), 180.0))


def _client_tick_gaps(frames: list[dict]) -> tuple[int, ...] | None:
    ticks = []
    for frame in frames:
        tick = frame.get("client_tick")
        if type(tick) is not int or tick < 0:
            return None
        ticks.append(tick)
    gaps = tuple(right - left for left, right in pairwise(ticks))
    return gaps if min(gaps, default=0) >= 0 else None


def _connection_windows(rotations: list[dict], indices: dict[int, int], attacks: dict[int, dict],
                        anchor_timeout_ns: int | None, observed_readiness: dict[int, int] | None,
                        post_attack_updates: int = RADIUS) -> tuple[Window, ...]:
    windows = []
    timeout_ns = anchor_timeout_ns if anchor_timeout_ns is not None else 2 * SECOND
    for anchor, event in attacks.items():
        if observed_readiness is not None and anchor not in observed_readiness:
            continue
        center = indices.get(anchor)
        if center is None or center < RADIUS or center + post_attack_updates >= len(rotations):
            continue
        frames = rotations[center - RADIUS:center + post_attack_updates + 1]
        if any(frame["sequence"] != anchor - RADIUS + i for i, frame in enumerate(frames)):
            continue
        timestamp = event["elapsed_nanos"]
        input_end = max(timestamp, frames[-1]["elapsed_nanos"])
        if observed_readiness is None:
            ready = input_end
            if ready - timestamp >= timeout_ns:
                continue
        else:
            ready = observed_readiness[anchor]
            if ready < input_end:
                raise ValueError("recorded window readiness precedes its input")
            if windows and ready < windows[-1].ready:
                raise ValueError("recorded window readiness is out of attack order")
        windows.append(Window(timestamp, ready, _features(frames), anchor,
                              _target_geometry(event.get("target_geometry")), frames[0]["elapsed_nanos"], input_end,
                              _client_tick_gaps(frames)))
    if observed_readiness is not None and len(windows) != len(observed_readiness):
        raise ValueError("recorded window readiness has no complete attack window")
    return tuple(windows)


def _timestamp_ns(value: str) -> int:
    if not isinstance(value, str):
        raise ValueError("recording time must be an ISO-8601 timestamp with a time zone")
    try:
        date = datetime.fromisoformat(value)
    except ValueError as error:
        raise ValueError("recording time must be an ISO-8601 timestamp with a time zone") from error
    if date.utcoffset() is None:
        raise ValueError("recording time must include a time zone")
    elapsed = date - UNIX_EPOCH
    return (elapsed.days * 86400 + elapsed.seconds) * SECOND + elapsed.microseconds * 1000


def _source_id(entry: dict) -> str | None:
    value = entry.get("source_id")
    if value is not None and (not isinstance(value, str) or not value.strip()):
        raise ValueError("recording source_id must be a non-empty string")
    return value


def _recording_entry(trace: dict, entry: dict) -> dict:
    version = trace.get("schema_version", 1)
    if type(version) is not int or version not in (1, 2):
        raise ValueError("unsupported replay schema_version")
    if version == 1:
        return entry
    metadata = trace.get("metadata", {})
    if not isinstance(metadata, dict):
        raise ValueError("replay metadata must be an object")
    fields = ("recorded_at", "server_id", "match_id", "source_id", "plugin_version", "client_version", "server_version")
    return {key: metadata[key] for key in fields if metadata.get(key) is not None} | entry


def _match_id(value: object) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ValueError("recording match_id must be a non-empty string")
    return value.strip()


def _recording_matches(trace: dict, entry: dict) -> tuple[str, tuple[str, ...]]:
    declared = entry.get("match_ids", [])
    if not isinstance(declared, list):
        raise ValueError("recording match_ids must be a list")
    matches = [_match_id(value) for value in declared]
    matches.extend(_match_id(event["match_id"]) for event in trace["events"]
                   if event["kind"] == "attack" and "match_id" in event)
    primary = entry.get("match_id")
    recorded = _recording_entry(trace, {}).get("match_id")
    if recorded is not None and recorded != primary:
        matches.append(_match_id(recorded))
    match_ids = tuple(dict.fromkeys(matches))
    if primary is None:
        primary = match_ids[0] if len(match_ids) == 1 else trace["session_id"]
    return _match_id(primary), match_ids


def _marked_label_ranges(trace: dict, cheat_type: str) -> list[tuple[int, int, str, str]]:
    marks = trace["label_marks"]
    if not isinstance(marks, list):
        raise ValueError("recording label_marks must be a list")
    labels = (LEGIT, CHEAT, "unknown")
    if trace["label"] not in labels:
        raise ValueError("recording labels must be legit, cheat or unknown")
    changes = {0: trace["label"]}
    duration = trace["duration_nanos"]
    last = 0
    for mark in marks:
        if not isinstance(mark, dict):
            raise ValueError("each recording label mark must be an object")
        at, label = mark.get("elapsed_nanos"), mark.get("label")
        if type(at) is not int or not last <= at <= duration:
            raise ValueError("recording label marks must be ordered and inside the replay")
        if label not in labels:
            raise ValueError("recording labels must be legit, cheat or unknown")
        if "evidence" in mark and not isinstance(mark["evidence"], str):
            raise ValueError("recording label mark evidence must be a string")
        changes[at] = label
        last = at

    ranges = []
    for start, end in pairwise((*changes, duration)):
        label = changes[start]
        if label == "unknown" or start == end:
            continue
        if ranges and ranges[-1][1] == start and ranges[-1][2] == label:
            start = ranges.pop()[0]
        ranges.append((start, end, label, cheat_type))
    return ranges


def _labelled_ranges(trace: dict, entry: dict) -> list[tuple[int, int, str, str]]:
    cheat_type = entry.get("cheat_type", "unspecified")
    if "intervals" not in entry:
        if "label_marks" in trace:
            return _marked_label_ranges(trace, cheat_type)
        return [(0, trace["duration_nanos"], trace["label"], cheat_type)]
    intervals = entry["intervals"]
    if not isinstance(intervals, list):
        raise ValueError(f"labelled intervals must be a list: {trace['session_id']}")
    return [(round(interval["start_ms"] * 1e6), round(interval["end_ms"] * 1e6),
             interval["label"], interval.get("cheat_type", cheat_type)) for interval in intervals]


def _trace_episodes(trace: dict, entry: dict, anchor_timeout_ns: int | None = None, *,
                    post_attack_updates: int = RADIUS) -> list[Episode]:
    if not 0 <= post_attack_updates <= RADIUS:
        raise ValueError("post-attack update count must be between zero and the V2 radius")
    if trace["dropped_events"]:
        raise ValueError(f"capture exceeded its event capacity: {trace['session_id']}")
    entry = _recording_entry(trace, entry)
    primary_match, match_ids = _recording_matches(trace, entry)
    source_id = _source_id(entry)
    recorded_ns = None
    if entry.get("recorded_at") is not None:
        started = _timestamp_ns(entry["recorded_at"])
        recorded_ns = (started, started + trace["duration_nanos"])
    segments = defaultdict(list)
    last = 0
    records_readiness = trace.get("recorded_window_readiness", False)
    event_kinds = {"rotation", "attack", "window_ready"} if records_readiness else {"rotation", "attack"}
    if trace.get("schema_version") == 2:
        event_kinds.update(("movement", "damage"))
    current_segment = None
    for event in trace["events"]:
        now = event["elapsed_nanos"]
        if type(now) is not int or not last <= now <= trace["duration_nanos"] or event["kind"] not in event_kinds:
            raise ValueError("invalid replay event or timestamp")
        segment = event["segment"]
        if segment != current_segment and segment in segments:
            raise ValueError("recording reuses a closed connection segment")
        current_segment = segment
        last = now
        segments[segment].append(event)

    segment_ends = trace.get("segment_ends", {})
    if not isinstance(segment_ends, dict) or segment_ends.keys() - segments.keys():
        raise ValueError("recording has invalid connection segment ends")

    ranges = _labelled_ranges(trace, entry)
    if any(not 0 <= start < end <= trace["duration_nanos"] for start, end, _, _ in ranges) or any(
        previous[1] > following[0] for previous, following in pairwise(ranges)
    ):
        raise ValueError("labelled intervals must be ordered, disjoint and inside the replay")

    normal_spans = []
    trace_cheat_types = frozenset(cheat_type for _, _, label, cheat_type in ranges if label == CHEAT)
    for start, end, label, _ in ranges:
        if label not in (CHEAT, LEGIT):
            raise ValueError("each labelled interval must be cheat or legit")
        if label == LEGIT:
            if normal_spans and normal_spans[-1][1] == start:
                start, _ = normal_spans.pop()
            normal_spans.append((start, end))

    episodes = []
    segment_entries = list(segments.items())
    for segment_index, (segment, events) in enumerate(segment_entries):
        next_event = (segment_entries[segment_index + 1][1][0]["elapsed_nanos"]
                      if segment_index + 1 < len(segment_entries) else None)
        last_event = events[-1]["elapsed_nanos"]
        ended_at = segment_ends.get(segment, next_event)
        if segment in segment_ends:
            limit = trace["duration_nanos"] if next_event is None else next_event
            if type(ended_at) is not int or not last_event <= ended_at <= limit:
                raise ValueError("recording has an out-of-order connection segment end")
        rotations = [event for event in events if event["kind"] == "rotation"]
        indices = {frame["sequence"]: i for i, frame in enumerate(rotations)}
        if len(indices) != len(rotations) or any(
            not math.isfinite(frame["delta_yaw"]) or not math.isfinite(frame["delta_pitch"])
            for frame in rotations
        ):
            raise ValueError("invalid rotation updates in one connection segment")
        anchors = {}
        attack_times = []
        observed = {} if records_readiness and anchor_timeout_ns is None and post_attack_updates == RADIUS else None
        for event in events:
            if event["kind"] == "attack":
                attack_times.append(event["elapsed_nanos"])
                anchors.setdefault(event["sequence"], event)
            elif event["kind"] == "window_ready" and observed is not None:
                anchor = event["sequence"]
                if anchor not in anchors or anchor in observed:
                    raise ValueError("recorded window readiness has no distinct prior attack")
                observed[anchor] = event["elapsed_nanos"]
        connection = RecordedConnection(
            tuple(attack_times),
            _connection_windows(rotations, indices, anchors, anchor_timeout_ns, observed, post_attack_updates),
            tuple(normal_spans),
            ended_at,
        )
        window_attacks = [window.attack for window in connection.windows]

        for start, end, label, cheat_type in ranges:
            segment_start = max(start, events[0]["elapsed_nanos"])
            segment_end = min(end, max(last_event + 1, segment_ends.get(segment, last_event)))
            if segment_start >= segment_end:
                continue
            start_attack = bisect_left(connection.attacks, segment_start)
            end_attack = bisect_left(connection.attacks, segment_end)
            selected = connection.attacks[start_attack:end_attack]
            if not selected:
                active_at_start = (start_attack > 0
                                   and connection.attacks[start_attack - 1] + COMBAT_ACTIVITY_NS > segment_start)
                if label != LEGIT or not active_at_start:
                    continue
            first_window = bisect_left(window_attacks, segment_start)
            last_window = bisect_left(window_attacks, segment_end)
            windows = tuple(window for window in connection.windows[first_window:last_window]
                            if window.first_rotation >= start and window.input_end < end)
            episodes.append(Episode(
                trace["session_id"], trace["player_key"], primary_match,
                segment, segment_start, segment_end, label, cheat_type, selected, windows,
                entry.get("server_id"), connection=connection, trace_cheat_types=trace_cheat_types,
                source_id=source_id, recorded_ns=recorded_ns, match_ids=match_ids,
            ))
    return episodes


def _manifest_recordings(path: Path, *, manifest_bytes: bytes | None = None) -> Iterable[tuple[dict, dict, bytes]]:
    if manifest_bytes is None:
        manifest_bytes = path.read_bytes()
    manifest = json.loads(manifest_bytes.decode("utf-8"))
    seen = set()
    for entry in manifest["recordings"]:
        content = (path.parent / entry["path"]).read_bytes()
        trace = json.loads(content)
        if trace["session_id"] in seen:
            raise ValueError("same replay occurs more than once in the manifest")
        seen.add(trace["session_id"])
        yield trace, _recording_entry(trace, entry), content


def load_manifest(path: Path, captures: dict[str, str] | None = None,
                  anchor_timeout_ns: int | None = None, *,
                  identities: list[CaptureIdentity] | None = None,
                  on_capture: Callable[[dict, dict], None] | None = None,
                  manifest_bytes: bytes | None = None) -> list[Episode]:
    episodes = []
    for trace, entry, content in _manifest_recordings(path, manifest_bytes=manifest_bytes):
        if captures is not None:
            captures[trace["session_id"]] = hashlib.sha256(content).hexdigest()
        episodes.extend(_trace_episodes(trace, entry, anchor_timeout_ns))
        if identities is not None:
            identities.append(_capture_identity(trace, entry))
        if on_capture is not None:
            on_capture(trace, entry)
    return episodes


def _capture_identity(trace: dict, entry: dict) -> CaptureIdentity:
    entry = _recording_entry(trace, entry)
    primary_match, match_ids = _recording_matches(trace, entry)
    input_events = []
    segments = {}
    start = None
    for event in trace["events"]:
        kind = event["kind"]
        if kind not in ("rotation", "attack"):
            continue
        elapsed = event["elapsed_nanos"]
        if start is None:
            start = elapsed
        sequence = event["sequence"]
        segment, first_sequence = segments.setdefault(event["segment"], (len(segments), sequence))
        point = (kind, segment, sequence - first_sequence, elapsed - start)
        if kind == "rotation":
            point = (*point, float(event["delta_yaw"]), float(event["delta_pitch"]))
        input_events.append(point)
    signature = None
    if input_events:
        signature = hashlib.sha256(json.dumps(input_events, separators=(",", ":")).encode()).hexdigest()
    capture = trace["session_id"]
    return CaptureIdentity(capture, trace["player_key"], primary_match, _source_id(entry), signature, match_ids)


def _groups(episodes: list[Episode], *, by_server: bool = False) -> list[list[Episode]]:
    parent = list(range(len(episodes)))

    def root(index: int) -> int:
        while index != parent[index]:
            parent[index] = parent[parent[index]]
            index = parent[index]
        return index

    seen = {}
    for i, episode in enumerate(episodes):
        keys = [("player", episode.player.casefold()), ("match", episode.match), ("trace", episode.trace_id)]
        keys.extend(("match", match_id) for match_id in episode.match_ids if match_id != episode.match)
        if episode.source_id is not None:
            keys.append(("source", episode.source_id))
        if by_server and episode.server:
            keys.append(("server", episode.server))
        for key in keys:
            previous = seen.setdefault(key, i)
            parent[root(i)] = root(previous)

    groups = defaultdict(list)
    for i, episode in enumerate(episodes):
        groups[root(i)].append(episode)
    return list(groups.values())


def _partition(groups: list[list[Episode]], sizes: tuple[int, ...], seed: int) -> list[list[Episode]] | None:
    if min(sizes) < 1 or sum(sizes) != len(groups):
        return None
    labels = {id(group): _window_labels(group) for group in groups}
    partition_count = len(sizes)
    dual_count = sum(len(kinds) == 2 for kinds in labels.values())
    if (dual_count < sizes.count(1)
            or any(sum(label in kinds for kinds in labels.values()) < partition_count for label in (LEGIT, CHEAT))):
        return None
    rng = random.Random(seed)
    shuffled = list(groups)
    boundaries = (0, *accumulate(sizes))
    for _ in range(512):
        rng.shuffle(shuffled)
        partitions = [shuffled[start:end] for start, end in zip(boundaries, boundaries[1:])]
        if all(set().union(*(labels[id(group)] for group in part)) == {LEGIT, CHEAT} for part in partitions):
            return [[episode for group in part for episode in group] for part in partitions]

    # Seed each partition with label coverage before filling its remaining slots.
    pools = defaultdict(list)
    for group in shuffled:
        pools[labels[id(group)]].append(group)
    dual = pools[frozenset((LEGIT, CHEAT))]
    partitions = [[] for _ in sizes]
    for index in sorted(range(partition_count), key=sizes.__getitem__):
        if dual:
            partitions[index].append(dual.pop())
        else:
            partitions[index].extend(pools[frozenset((label,))].pop() for label in (LEGIT, CHEAT))
    rest = [group for pool in pools.values() for group in pool]
    rng.shuffle(rest)
    remaining = iter(rest)
    for partition, size in zip(partitions, sizes, strict=True):
        partition.extend(next(remaining) for _ in range(size - len(partition)))
    return [[episode for group in part for episode in group] for part in partitions]


def _window_labels(episodes: list[Episode]) -> frozenset[str]:
    return frozenset(episode.label for episode in episodes if episode.windows)


def _split_development(groups: list[list[Episode]], test: list[Episode], seed: int,
                       held_out: str) -> dict[str, list[Episode]]:
    count = len(groups)
    calibration_size = max(2 if count >= 4 else 1, round(count * 0.2))
    parts = _partition(groups, (count - calibration_size, calibration_size), seed)
    if parts is None:
        raise ValueError(f"need independent training and calibration groups outside the held-out {held_out}")
    return dict(zip(PARTS, [*parts, test], strict=True))


def _mentions_cheat_type(episode: Episode, cheat_type: str) -> bool:
    return (cheat_type in episode.trace_cheat_types
            or (episode.label == CHEAT and episode.cheat_type == cheat_type))


def split_episodes(episodes: list[Episode], seed: int, holdout_server: str | None = None,
                   *, holdout_cheat_type: str | None = None,
                   holdout_since_ns: int | None = None) -> dict[str, list[Episode]]:
    groups = _groups(episodes)
    if holdout_since_ns is not None:
        test = [episode for episode in episodes
                if episode.recorded_ns is not None and episode.recorded_ns[0] >= holdout_since_ns
                and (holdout_server is None or episode.server == holdout_server)]
        if not any(episode.windows for episode in test):
            raise ValueError("the chronological holdout has no labelled rotation windows")
        if holdout_cheat_type is not None and not any(
            episode.label == CHEAT and episode.cheat_type == holdout_cheat_type and episode.attacks for episode in test
        ):
            raise ValueError(f"no labelled attacks for held-out cheat type {holdout_cheat_type!r} in the chronological holdout")
        development = [group for group in groups if all(
            episode.recorded_ns is not None and episode.recorded_ns[1] <= holdout_since_ns
            and (holdout_server is None or (episode.server and episode.server != holdout_server))
            and (holdout_cheat_type is None or not _mentions_cheat_type(episode, holdout_cheat_type))
            for episode in group
        )]
        return _split_development(development, test, seed, "recording time and any requested server or cheat type")

    if holdout_server is not None:
        test = [episode for episode in episodes if episode.server == holdout_server]
        if not any(episode.windows for episode in test):
            raise ValueError("the held-out server has no labelled rotation windows")
        if holdout_cheat_type is not None and not any(
            episode.label == CHEAT and episode.cheat_type == holdout_cheat_type and episode.attacks for episode in test
        ):
            raise ValueError(f"no labelled attacks for held-out cheat type {holdout_cheat_type!r} on the held-out server")
        development = [group for group in groups if all(
            episode.server and episode.server != holdout_server
            and (holdout_cheat_type is None or not _mentions_cheat_type(episode, holdout_cheat_type))
            for episode in group
        )]
        held_out = "server and cheat type" if holdout_cheat_type is not None else "server"
        return _split_development(development, test, seed, held_out)

    if holdout_cheat_type is not None:
        if not any(episode.label == CHEAT and episode.cheat_type == holdout_cheat_type and episode.attacks
                   for episode in episodes):
            raise ValueError(f"no labelled attacks for held-out cheat type {holdout_cheat_type!r}")
        test_groups, development = [], []
        for group in groups:
            is_heldout = any(_mentions_cheat_type(episode, holdout_cheat_type) for episode in group)
            (test_groups if is_heldout else development).append(group)
        normal_groups = [group for group in development if _window_labels(group) == {LEGIT}
                         and all(episode.label == LEGIT for episode in group)]
        supported_normal_groups = sum(LEGIT in _window_labels(group) for group in development)
        normal_reserve = min(len(normal_groups), max(1, round(len(normal_groups) * 0.2)),
                             max(0, supported_normal_groups - 2))
        test_normals = random.Random(seed).sample(normal_groups, normal_reserve)
        reserved = {id(group) for group in test_normals}
        development = [group for group in development if id(group) not in reserved]
        test = [episode for group in (*test_groups, *test_normals) for episode in group]
        return _split_development(development, test, seed, "cheat type")

    held_out = max(1, round(len(groups) * 0.2))
    if len(groups) >= 6:
        held_out = max(2, held_out)
    parts = _partition(groups, (held_out, held_out, len(groups) - 2 * held_out), seed)
    if parts is not None:
        calibration, test, training = parts
        return {"train": training, "calibration": calibration, "test": test}
    raise ValueError("need independent labelled windows of both classes in all three splits")


def _sample_windows(episodes: list[Episode]) -> Iterable[tuple[str, Episode, Window]]:
    for episode in episodes:
        for index, window in enumerate(episode.windows):
            sample_id = f"{episode.trace_id}/{episode.segment}/{episode.start}/{index}"
            yield sample_id, episode, window


def _dataset(episodes: list[Episode], width: int) -> Dataset:
    return make_dataset([LabelledSample(key, episode.player, window.features[:width], episode.label)
                         for key, episode, window in _sample_windows(episodes)])


def _rotation_training_weights(episodes: list[Episode], dataset: Dataset, share: float) -> list[float]:
    if not 0 <= share <= 1:
        raise ValueError("training rotation weight must be between zero and one")
    covered = Counter()
    ranges = {}
    for key, episode, window in _sample_windows(episodes):
        if window.anchor is None:
            continue
        capture = episode.trace_id, episode.segment, episode.label
        rotations = range(window.anchor - RADIUS, window.anchor + RADIUS + 1)
        ranges[key] = capture, rotations
        covered.update((capture, rotation) for rotation in rotations)

    mass = Counter()
    counts = Counter()
    raw_weights = []
    for sample in dataset.samples:
        exposure = ranges.get(sample.sample_id)
        if exposure is None:
            raw = float(ROTATIONS_PER_WINDOW)
        else:
            capture, rotations = exposure
            raw = math.fsum(1 / covered[capture, rotation] for rotation in rotations)
        group = sample.label, sample.player_name.casefold()
        raw_weights.append((raw, group))
        mass[group] += raw
        counts[group] += 1

    # Each covered rotation contributes one unit across all windows that contain it.
    # Rescale within each class and player to preserve the existing per-player training mass.
    return [weight * ((1 - share) + share * raw * counts[group] / mass[group])
            for (raw, group), weight in zip(raw_weights, player_weights(dataset), strict=True)]


def _family_training_weights(episodes: list[Episode], dataset: Dataset, importance: list[float]) -> list[float]:
    families = {}
    for key, episode, _ in _sample_windows(episodes):
        if episode.label != CHEAT or not isinstance(episode.cheat_type, str):
            continue
        family = episode.cheat_type.strip().casefold()
        if family not in {"", "unspecified"}:
            families[key] = family

    groups = [(families[sample.sample_id], sample.player_name.casefold()) if sample.sample_id in families else None
              for sample in dataset.samples]
    masses = Counter()
    for group, weight in zip(groups, importance, strict=True):
        if group is not None:
            masses[group] += weight
    players_per_family = Counter(family for family, _ in masses)
    if len(players_per_family) < 2:
        return importance

    # Keep normal and untagged samples at their original mass. Divide the tagged positive mass
    # equally between families, then equally between players within each family.
    family_mass = math.fsum(masses.values()) / len(players_per_family)
    return [weight * family_mass / (masses[group] * players_per_family[group[0]]) if group is not None else weight
            for group, weight in zip(groups, importance, strict=True)]


@dataclass(frozen=True)
class _ReplayWeightedTrainer:
    trainer: MotionTrainer | WeightedLogisticTrainer
    importance: list[float]
    rotation_weight: float
    family_balance: bool

    @property
    def name(self) -> str:
        name = self.trainer.name
        if self.rotation_weight:
            name += f"-rotation-weight-{self.rotation_weight:g}-v1"
        if self.family_balance:
            name += "-family-balanced-v1"
        return name

    def fit(self, features: Sequence[Sequence[float]], labels: Sequence[int]) -> Predictor:
        return self.trainer.fit_weighted(features, labels, self.importance)


def _fit_candidate_model(training: list[Episode], candidate: Candidate,
                         calibration: list[Episode] | None = None) -> TrainedModel:
    dataset = _dataset(training, candidate.width)
    trainer = candidate.trainer
    if candidate.training_rotation_weight or candidate.training_family_balance:
        if not isinstance(trainer, (MotionTrainer, WeightedLogisticTrainer)):
            raise ValueError("weighted replay training requires a trainer that accepts sample weights")
        share = candidate.training_rotation_weight
        weights = _rotation_training_weights(training, dataset, share) if share else player_weights(dataset)
        if candidate.training_family_balance:
            weights = _family_training_weights(training, dataset, weights)
        trainer = _ReplayWeightedTrainer(trainer, weights, share, candidate.training_family_balance)
    calibrating = _dataset(calibration, candidate.width) if calibration is not None else None
    return train_model(dataset, trainer, calibrating)


def _batch_times(windows: tuple[Window, ...]) -> list[int]:
    sent = []
    for window in windows:
        if sent and window.ready < sent[-1][0] + SECOND // 10 and len(sent[-1]) < 8:
            sent[-1].append(window.ready)
        else:
            sent.append([window.ready])
    return [
        dispatch for batch in sent
        for dispatch in [batch[-1] if len(batch) == 8 else batch[0] + SECOND // 10]
        for _ in batch
    ]


def _delivered_signals(
    episodes: list[Episode], scores: list[list[float]], *,
    arrivals_by_connection: Mapping[tuple[str, str], Sequence[int | None]] | None = None,
) -> tuple[list[Episode], list[list[float]], list[list[int]], Counter]:
    """Filter missing responses while retaining the number and timing of eligible attacks."""
    delivered_episodes, delivered_scores, arrival_times = [], [], []
    transport = Counter()
    for episode, scores_for_episode in zip(episodes, scores, strict=True):
        delivery = episode.delivery
        if arrivals_by_connection is None and delivery is None:
            delivered_episodes.append(episode)
            delivered_scores.append(scores_for_episode)
            arrival_times.append(_batch_times(episode.windows))
            continue

        if arrivals_by_connection is not None:
            arrivals = arrivals_by_connection[episode.trace_id, episode.segment]
        else:
            assert delivery is not None
            arrivals = delivery.arrival_times
        visible_windows, visible_scores, visible_times = [], [], []
        for window, score, at in zip(episode.windows, scores_for_episode, arrivals, strict=True):
            if at is not None:
                if arrivals_by_connection is not None and (at < window.ready or (visible_times and at < visible_times[-1])):
                    raise ValueError("shared replay arrivals must be ordered and follow window readiness")
                visible_windows.append(window)
                visible_scores.append(score)
                visible_times.append(at)
        if arrivals_by_connection is not None:
            transport.update(available_windows=len(episode.windows), delivered_windows=len(visible_windows))
        else:
            assert delivery is not None
            transport.update({
                "submitted_windows": len(episode.windows),
                "delivered_windows": len(visible_windows),
                "dispatched_batches": delivery.dispatched_batches,
                "queue_rejections": delivery.queue_rejections,
                "expired_in_queue": delivery.expired_in_queue,
                "expired_in_flight": delivery.expired_in_flight,
                "server_accepted_windows": delivery.server_accepted_windows,
                "http_429_responses": delivery.http_429_responses,
                "quota_rejected_windows": delivery.quota_rejected_windows,
                "quota_pause_rejections": delivery.quota_pause_rejections,
                "quota_queue_replacements": delivery.quota_queue_replacements,
            })
        delivered_episodes.append(replace(episode, windows=tuple(visible_windows), delivery=None))
        delivered_scores.append(visible_scores)
        arrival_times.append(visible_times)
    return delivered_episodes, delivered_scores, arrival_times, transport


def _with_delivery(episode: Episode, profile: TransportProfile,
                   selected: Sequence[tuple[int, int]] | None = None) -> Episode:
    if selected is None:
        windows = episode.windows
        submissions = [(episode.player, window.ready) for window in windows]
        original_ready_times = None
    else:
        windows = tuple(episode.windows[index] for index, _ in selected)
        submissions = [(episode.player, at) for _, at in selected]
        original_ready_times = [window.ready for window in windows]
    delivery = simulate_delivery(submissions, profile, original_ready_times=original_ready_times)
    return replace(episode, windows=windows, delivery=delivery)


def _combat_seconds(episode: Episode, attacks: Sequence[int] | None = None) -> float:
    end = episode.start
    duration = 0
    if attacks is None:
        attacks = episode.attacks
    first = bisect_right(attacks, episode.start - COMBAT_ACTIVITY_NS)
    last = bisect_left(attacks, episode.end)
    for attack in attacks[first:last]:
        until = min(episode.end, attack + COMBAT_ACTIVITY_NS)
        duration += max(0, until - max(end, attack))
        end = max(end, until)
    return duration / SECOND


def _vote_timing(episode: Episode, max_vote_age_ns: int, max_attack_gap_ratio: float) -> tuple[Sequence[int], set[int] | None]:
    if not max_vote_age_ns and not max_attack_gap_ratio:
        return (), None
    times = [window.attack for window in episode.windows]
    eligible = regular_vote_ends(times, episode.attacks, max_attack_gap_ratio) if max_attack_gap_ratio else None
    return times, eligible


def _alert_times(labels: Sequence[VerdictLabel], times: Sequence[int], *, attack_times: Sequence[int] = (),
                 max_vote_age_ns: int = 0, eligible_vote_ends: set[int] | None = None) -> list[int]:
    votes = deque(maxlen=VOTE_WINDOW)
    alerts = []
    for index, (label, at) in enumerate(zip(labels, times, strict=True)):
        votes.append(label.value)
        if (len(votes) == VOTE_WINDOW and (eligible_vote_ends is None or index in eligible_vote_ends)
                and (not max_vote_age_ns or fits_vote_age(attack_times, index, max_vote_age_ns))
                and votes.count("cheat_like") >= CHEAT_VOTES):
            alerts.append(at)
            votes.clear()
    return alerts


def _alert_p95(delays: Sequence[float]) -> float | None:
    return quantiles(delays, n=20, method="inclusive")[18] if len(delays) > 1 else next(iter(delays), None)


def _normal_alert_count(alerts: Sequence[int]) -> int:
    count = 0
    last_alert = -5 * SECOND
    for at in alerts:
        if at - last_alert >= 5 * SECOND:
            count += 1
            last_alert = at
    return count


def _recall_lower_95(recall: float, group_sizes: Sequence[int], players: int) -> float:
    squared_weights = sum((size / players) ** 2 for size in group_sizes)
    margin = math.sqrt(-math.log(0.05) * squared_weights / 2)
    return max(0.0, recall - margin)


def _summarize(episodes: list[Episode], scores: list[list[float]],
               thresholds: Thresholds, *, confidence: bool = False,
               dispatch_times: list[list[int]] | None = None, rotation_coverage: int = 0,
               max_vote_age_ns: int = 0, max_attack_gap_ratio: float = 0.0,
               replayed_alerts: Sequence[list[int]] | None = None,
               confidence_groups: list[list[Episode]] | None = None) -> dict:
    normal_seconds = 0.0
    false_alerts = 0
    verdicts = Counter()
    cohorts = defaultdict(lambda: dict(episodes=0, detected=0, within_10s=0, within_30s=0, within_60s=0,
                                       eligible_attacks=0, scored_windows=0, decisive_windows=0))
    delays = []
    delays_by_type = defaultdict(list)
    exposures: dict[int, tuple[int, float]] = {}
    positive_episodes = Counter()
    timely_detections = Counter()
    restricted_delays = Counter()
    positive_by_type = defaultdict(Counter)
    timely_by_type = defaultdict(Counter)
    eligible_by_label = Counter()
    scored_by_label = Counter()
    decisive_by_label = Counter()
    vote_eligible_by_label = Counter()
    geometry_by_label = Counter({
        label: sum(window.target_geometry is not None for episode in episodes if episode.label == label
                   for window in episode.windows)
        for label in (LEGIT, CHEAT)
    })
    transport = Counter()
    if dispatch_times is None:
        episodes, scores, dispatch_times, transport = _delivered_signals(episodes, scores)
    tick_coverage = Counter()
    for index, (episode, values, times) in enumerate(zip(episodes, scores, dispatch_times, strict=True)):
        eligible_by_label[episode.label] += len(episode.attacks)
        scored_by_label[episode.label] += len(values)
        tick_coverage[episode.label] += sum(window.client_tick_gaps is not None for window in episode.windows)
        labels = [classify(value, thresholds) for value in values]
        verdicts.update(label.value for label in labels)
        decisive = sum(label is not VerdictLabel.UNCERTAIN for label in labels)
        decisive_by_label[episode.label] += decisive
        if replayed_alerts is not None:
            alerts = replayed_alerts[index]
        elif rotation_coverage:
            alerts = covered_alert_times(labels, times, [window.anchor for window in episode.windows], rotation_coverage)
        else:
            attack_times, eligible_ends = _vote_timing(episode, max_vote_age_ns, max_attack_gap_ratio)
            alerts = _alert_times(labels, times, attack_times=attack_times, max_vote_age_ns=max_vote_age_ns,
                                  eligible_vote_ends=eligible_ends)
            possible_ends = eligible_ends if eligible_ends is not None else range(VOTE_WINDOW - 1, len(values))
            if (max_vote_age_ns or max_attack_gap_ratio) and any(
                fits_vote_age(attack_times, index, max_vote_age_ns) for index in possible_ends
            ):
                vote_eligible_by_label[episode.label] += 1
        if episode.label == LEGIT:
            attacks = episode.connection.attacks if replayed_alerts is not None and episode.connection else None
            seconds = _combat_seconds(episode, attacks)
            normal_seconds += seconds
            count = _normal_alert_count(alerts)
            false_alerts += count
            if confidence:
                exposures[id(episode)] = (count, seconds)
        else:
            player = episode.player.casefold()
            positive_episodes[player] += 1
            cheat_type = episode.cheat_type
            positive_by_type[cheat_type][player] += 1
            cohort = cohorts[cheat_type]
            cohort["episodes"] += 1
            cohort["eligible_attacks"] += len(episode.attacks)
            cohort["scored_windows"] += len(values)
            cohort["decisive_windows"] += decisive
            delay = (alerts[0] - episode.attacks[0]) / SECOND if alerts else math.inf
            restricted_delays[player] += min(30.0, delay)
            if alerts:
                delays.append(delay)
                delays_by_type[cheat_type].append(delay)
                cohort["detected"] += 1
                timely_detections[player] += int(delay <= 30)
                timely_by_type[cheat_type][player] += int(delay <= 30)
                for seconds in (10, 30, 60):
                    cohort[f"within_{seconds}s"] += int(delay <= seconds)

    for cheat_type, cohort in cohorts.items():
        players = positive_by_type[cheat_type]
        cohort["players"] = len(players)
        cohort["player_macro_recall_at_30s"] = fmean(
            timely_by_type[cheat_type][player] / count for player, count in players.items()
        )
        cohort["first_alert_seconds_p95"] = _alert_p95(delays_by_type[cheat_type])

    normal_hours = normal_seconds / 3600
    rate = false_alerts / normal_hours * 1000 if normal_hours else None
    result = {
        "normal_hours": normal_hours, "false_alerts": false_alerts, "false_alerts_per_1000h": rate,
        "eligible_attacks": sum(len(episode.attacks) for episode in episodes),
        "scored_windows": sum(verdicts.values()), "verdicts": dict(verdicts), "cheat_types": dict(cohorts),
        "coverage_by_label": {
            label: {"eligible_attacks": eligible_by_label[label], "scored_windows": scored_by_label[label]}
            for label in (LEGIT, CHEAT)
        },
        "target_geometry_windows_by_label": dict(geometry_by_label),
        "client_tick_windows_by_label": {label: tick_coverage[label] for label in (LEGIT, CHEAT)},
        "decisive_coverage_by_label": {
            label: {
                "decisive_windows": decisive_by_label[label],
                "uncertain_windows": scored_by_label[label] - decisive_by_label[label],
                "fraction_of_eligible_attacks": decisive_by_label[label] / eligible_by_label[label]
                if eligible_by_label[label] else None,
            }
            for label in (LEGIT, CHEAT)
        },
        "first_alert_seconds_p50": median(delays) if delays else None,
        "first_alert_seconds_p95": _alert_p95(delays),
        "cheat_players": len(positive_episodes),
        "player_macro_recall_at_30s": fmean(
            timely_detections[player] / count for player, count in positive_episodes.items()
        ) if positive_episodes else None,
        "cheat_type_balanced_recall_at_30s": fmean(
            cohort["player_macro_recall_at_30s"] for cohort in cohorts.values()
        ) if cohorts else None,
        "restricted_mean_delay_at_30s": fmean(
            restricted_delays[player] / count for player, count in positive_episodes.items()
        ) if positive_episodes else None,
    }
    if transport:
        result["transport"] = dict(transport)
    if max_vote_age_ns or max_attack_gap_ratio:
        totals = Counter(episode.label for episode in episodes)
        result["vote_eligibility_by_label"] = {
            label: {"episodes": totals[label], "episodes_with_full_window": vote_eligible_by_label[label]}
            for label in (LEGIT, CHEAT)
        }
    groups = []
    if confidence:
        groups = _groups(episodes) if confidence_groups is None else confidence_groups
    if confidence and normal_hours:
        normal_masses = []
        for group in groups:
            members = [exposures[id(episode)] for episode in group if id(episode) in exposures]
            seconds = sum(duration for _, duration in members)
            if seconds > 0:
                normal_masses.append((sum(count for count, _ in members), seconds))
        result["independent_normal_groups"] = len(normal_masses)
        result["false_alert_rate_ci95"] = _confidence(normal_masses, false_alerts, normal_hours)
    if confidence and positive_episodes:
        group_sizes = []
        sizes_by_type = defaultdict(list)
        for group in groups:
            players = defaultdict(set)
            for episode in group:
                if episode.label == CHEAT:
                    players[episode.cheat_type].add(episode.player.casefold())
            if players:
                group_sizes.append(len(set().union(*players.values())))
            for cheat_type, members in players.items():
                sizes_by_type[cheat_type].append(len(members))
        result["independent_positive_groups"] = len(group_sizes)
        result["player_macro_recall_at_30s_lower_95"] = _recall_lower_95(
            result["player_macro_recall_at_30s"], group_sizes, len(positive_episodes),
        )
        for cheat_type, cohort in cohorts.items():
            cohort["independent_positive_groups"] = len(sizes_by_type[cheat_type])
            cohort["player_macro_recall_at_30s_lower_95"] = _recall_lower_95(
                cohort["player_macro_recall_at_30s"], sizes_by_type[cheat_type], cohort["players"],
            )
    return result


def _confidence(masses: list[tuple[int, float]], total: int, hours: float) -> dict:
    if total == 0:
        return {"lower": 0, "upper": -math.log(0.05) / hours * 1000, "method": "zero-count Poisson bound"}
    if len(masses) < 2:
        return {"lower": None, "upper": None, "method": "insufficient independent normal exposure"}
    rng = random.Random(0)
    rates = []
    for _ in range(1000):
        draws = rng.choices(masses, k=len(masses))
        rates.append(sum(row[0] for row in draws) * 3_600_000 / sum(row[1] for row in draws))
    cuts = quantiles(rates, n=40, method="inclusive")
    return {"lower": cuts[0], "upper": cuts[-1], "method": "player and match cluster bootstrap"}


@dataclass(frozen=True)
class _PairedGroup:
    normal_seconds: float
    false_alert_delta: int
    positive_players: int
    recall_delta_sum: float
    restricted_delay_delta_sum: float
    shared_delays: list[tuple[float, float]]


def _paired_group(episodes: list[Episode], alerts: dict[int, tuple[list[int], list[int]]],
                  cheat_type: str | None) -> _PairedGroup:
    normal_seconds = 0.0
    false_alert_delta = 0
    episodes_per_player = Counter()
    recall_deltas = Counter()
    delay_deltas = Counter()
    shared = []
    for episode in episodes:
        baseline, candidate = alerts[id(episode)]
        if episode.label == LEGIT:
            attacks = episode.connection.attacks if episode.connection else None
            normal_seconds += _combat_seconds(episode, attacks)
            false_alert_delta += _normal_alert_count(candidate) - _normal_alert_count(baseline)
            continue
        if cheat_type is not None and episode.cheat_type != cheat_type:
            continue
        player = episode.player.casefold()
        episodes_per_player[player] += 1
        onset = episode.attacks[0]
        baseline_delay = (baseline[0] - onset) / SECOND if baseline else math.inf
        candidate_delay = (candidate[0] - onset) / SECOND if candidate else math.inf
        recall_deltas[player] += int(candidate_delay <= 30) - int(baseline_delay <= 30)
        delay_deltas[player] += min(30.0, candidate_delay) - min(30.0, baseline_delay)
        if max(baseline_delay, candidate_delay) <= 30:
            shared.append((baseline_delay, candidate_delay))
    return _PairedGroup(
        normal_seconds, false_alert_delta, len(episodes_per_player),
        math.fsum(recall_deltas[player] / count for player, count in episodes_per_player.items()),
        math.fsum(delay_deltas[player] / count for player, count in episodes_per_player.items()),
        shared,
    )


def _paired_deltas(groups: Sequence[_PairedGroup]) -> dict[str, float | None]:
    seconds = math.fsum(group.normal_seconds for group in groups)
    players = sum(group.positive_players for group in groups)
    shared = [pair for group in groups for pair in group.shared_delays]
    delay_delta = None
    if shared:
        baseline, candidate = zip(*shared, strict=True)
        delay_delta = _alert_p95(candidate) - _alert_p95(baseline)
    return {
        "player_macro_recall_at_30s": math.fsum(group.recall_delta_sum for group in groups) / players if players else None,
        "false_alerts_per_1000h": sum(group.false_alert_delta for group in groups) * 3_600_000 / seconds if seconds else None,
        "restricted_mean_delay_at_30s": math.fsum(group.restricted_delay_delta_sum for group in groups) / players if players else None,
        "shared_detection_p95_seconds": delay_delta,
    }


def _paired_comparison(episodes: list[Episode], baseline_alerts: list[list[int]], candidate_alerts: list[list[int]],
                       seed: int, *, cheat_type: str | None = None,
                       confidence_groups: list[list[Episode]] | None = None) -> dict:
    alerts = {id(episode): (baseline, candidate) for episode, baseline, candidate in
              zip(episodes, baseline_alerts, candidate_alerts, strict=True)}
    population_groups = _groups(episodes) if confidence_groups is None else confidence_groups
    groups = [_paired_group(group, alerts, cheat_type) for group in population_groups]
    if cheat_type is not None:
        groups = [group for group in groups if group.normal_seconds or group.positive_players]
    estimate = _paired_deltas(groups)
    positive_groups = sum(group.positive_players > 0 for group in groups)
    supporting_groups = {
        "player_macro_recall_at_30s": positive_groups,
        "false_alerts_per_1000h": sum(group.normal_seconds > 0 for group in groups),
        "restricted_mean_delay_at_30s": positive_groups,
        "shared_detection_p95_seconds": sum(bool(group.shared_delays) for group in groups),
    }
    samples: dict[str, list[float]] = {name: [] for name, count in supporting_groups.items() if count >= 2}
    rng = random.Random(seed)
    if samples:
        for _ in range(1000):
            draw = _paired_deltas(rng.choices(groups, k=len(groups)))
            for name, values in samples.items():
                if draw[name] is not None:
                    values.append(draw[name])

    deltas = {}
    for name, value in estimate.items():
        draws = samples.get(name, [])
        interval = None
        if supporting_groups[name] < 2 or len(draws) < 2:
            status = "insufficient_independent_groups"
        elif min(draws) == max(draws):
            status = "no_observed_bootstrap_variation"
        else:
            cuts = quantiles(draws, n=40, method="inclusive")
            interval = {"lower": cuts[0], "upper": cuts[-1]}
            status = "estimated"
        deltas[name] = {"delta": value, "interval_95": interval, "status": status,
                        "independent_groups": supporting_groups[name], "valid_draws": len(draws)}
    return {
        "delta_direction": "candidate minus baseline",
        "interval_method": "paired player, match and recording group bootstrap",
        "independent_groups": len(groups),
        "recorded_servers": len({episode.server for episode in episodes if episode.server}),
        "positive_players": sum(group.positive_players for group in groups),
        "shared_detections_within_30s": sum(len(group.shared_delays) for group in groups),
        "deltas": deltas,
    }


def _scores(model: TrainedModel, episodes: list[Episode], *, scorer: Scorer | None = None) -> list[list[float]]:
    predictor = predictor_from_artifact(model.artifact) if scorer is None else scorer
    width = model.feature_dimensions
    return [score_batch(predictor, [window.features[:width] for window in episode.windows])
            for episode in episodes]


def _fit_calibrated(training: list[Episode], calibration: list[Episode], candidate: Candidate,
                    budget: float) -> tuple[TrainedModel, dict]:
    model = _fit_candidate_model(training, candidate, calibration)
    fitted, report = _calibrate(model, calibration, _scores(model, calibration), budget, candidate.rotation_coverage,
                                candidate.max_vote_age_ns, candidate.max_attack_gap_ratio)
    if candidate.training_rotation_weight:
        report["training_rotation_weight"] = candidate.training_rotation_weight
    if candidate.training_family_balance:
        report["training_family_balance"] = True
    return fitted, report


def _normal_alert_boundary(calibration: list[Episode], scores: list[list[float]], rotation_coverage: int,
                            max_vote_age_ns: int, max_attack_gap_ratio: float) -> float:
    normal_limit = 0.0
    for episode, row in zip(calibration, scores, strict=True):
        if episode.label != LEGIT:
            continue
        anchors = [window.anchor for window in episode.windows] if rotation_coverage else []
        attack_times, eligible_ends = _vote_timing(episode, max_vote_age_ns, max_attack_gap_ratio)
        boundary = first_alert_boundary(row, anchors, rotation_coverage, attack_times=attack_times,
                                        max_vote_age_ns=max_vote_age_ns, eligible_vote_ends=eligible_ends)
        if boundary is not None:
            normal_limit = max(normal_limit, boundary)
    return normal_limit


def _fastest_zero_alert_threshold(calibration: list[Episode], scores: list[list[float]], times: list[list[int]],
                                   lowest_no_false_alert: float, rotation_coverage: int,
                                   max_vote_age_ns: int, max_attack_gap_ratio: float) -> float:
    chosen = 1.0
    for episode, row, dispatch_times in zip(calibration, scores, times, strict=True):
        if episode.label == LEGIT:
            continue
        through_deadline = bisect_right(dispatch_times, episode.attacks[0] + 30 * SECOND)
        anchors = [window.anchor for window in episode.windows[:through_deadline]] if rotation_coverage else []
        attack_times, eligible_ends = _vote_timing(episode, max_vote_age_ns, max_attack_gap_ratio)
        first_time = None
        limit_at_first_time = lowest_no_false_alert
        limits = alert_score_limits(row[:through_deadline], anchors, rotation_coverage, attack_times=attack_times,
                                    max_vote_age_ns=max_vote_age_ns, eligible_vote_ends=eligible_ends)
        for index, limit in limits:
            at = dispatch_times[index]
            if first_time is not None and at > first_time:
                break
            if limit >= lowest_no_false_alert:
                first_time = at
                limit_at_first_time = max(limit_at_first_time, limit)
        if first_time is not None:
            chosen = min(chosen, limit_at_first_time)
    return chosen


def _calibrate(model: TrainedModel, calibration: list[Episode], calibration_scores: list[list[float]],
               budget: float, rotation_coverage: int, max_vote_age_ns: int = 0,
               max_attack_gap_ratio: float = 0.0) -> tuple[TrainedModel, dict]:
    calibration, calibration_scores, times, transport = _delivered_signals(calibration, calibration_scores)
    normal_limit = _normal_alert_boundary(calibration, calibration_scores, rotation_coverage, max_vote_age_ns,
                                         max_attack_gap_ratio)
    normal_hours = sum(_combat_seconds(episode) for episode in calibration if episode.label == LEGIT) / 3600
    zero_alert_budget = 0 < normal_hours and budget * normal_hours < 1000
    lowest_no_false_alert = math.nextafter(normal_limit, math.inf)
    if zero_alert_budget and lowest_no_false_alert <= 1.0:
        # Keep each timely detection at its earliest usable dispatch time, then choose the
        # largest threshold that preserves those times and the zero-alert budget.
        operating_point = _fastest_zero_alert_threshold(
            calibration, calibration_scores, times, lowest_no_false_alert, rotation_coverage, max_vote_age_ns,
            max_attack_gap_ratio,
        )
        points = {operating_point}
        search = "exact zero-alert boundary"
    else:
        ordered = sorted({value for row in calibration_scores for value in row})
        points = {ordered[round(i * (len(ordered) - 1) / 15)] for i in range(16)} if ordered else set()
        points.update((model.thresholds.cheat_like, 1.0, normal_limit))
        if lowest_no_false_alert <= 1.0:
            points.add(lowest_no_false_alert)
        search = "sampled score thresholds"
    best = None
    chosen = model.thresholds
    for upper in sorted(point for point in points if point > 0):
        lower = min(model.thresholds.legit_like, math.nextafter(upper, 0))
        thresholds = Thresholds(cheat_like=upper, legit_like=lower)
        result = _summarize(calibration, calibration_scores, thresholds, dispatch_times=times,
                            rotation_coverage=rotation_coverage, max_vote_age_ns=max_vote_age_ns,
                            max_attack_gap_ratio=max_attack_gap_ratio)
        rate = result["false_alerts_per_1000h"]
        if rate is None or rate > budget:
            continue
        rank = (
            result["cheat_type_balanced_recall_at_30s"] or 0.0,
            -rate,
            upper,
        )
        if best is None or rank > best:
            best, chosen = rank, thresholds

    model = with_thresholds(model, chosen)
    calibration_summary = _summarize(calibration, calibration_scores, chosen, dispatch_times=times,
                                     rotation_coverage=rotation_coverage, max_vote_age_ns=max_vote_age_ns,
                                     max_attack_gap_ratio=max_attack_gap_ratio)
    if transport:
        calibration_summary["transport"] = dict(transport)
    return model, {
        "model_id": model.model_id,
        "calibration_budget_met": best is not None,
        "threshold_search": search,
        "calibration": calibration_summary,
    }


def evaluate(splits: dict, trainer: Trainer, width: int, budget: float) -> tuple[TrainedModel, dict]:
    model, report = _fit_calibrated(
        splits["train"], splits["calibration"], Candidate(trainer.name, width, trainer), budget,
    )
    report["test"] = _test_metrics(model, splits["test"], budget)
    return model, report


def _test_metrics(model: TrainedModel, episodes: list[Episode], budget: float,
                  rotation_coverage: int = 0, max_vote_age_ns: int = 0, max_attack_gap_ratio: float = 0.0) -> dict:
    report = _summarize(episodes, _scores(model, episodes), model.thresholds,
                        confidence=True, rotation_coverage=rotation_coverage, max_vote_age_ns=max_vote_age_ns,
                        max_attack_gap_ratio=max_attack_gap_ratio)
    report["false_alert_budget_evidence"] = _false_alert_evidence(report, budget)
    return report


def _false_alert_evidence(report: dict, budget: float) -> dict:
    observed = report["false_alerts_per_1000h"]
    interval_upper = report.get("false_alert_rate_ci95", {}).get("upper")
    hours = report["normal_hours"]
    log_tail = -math.log(0.05)
    minimum_hours = log_tail * 1000 / budget if budget > 0 else None
    count = report["false_alerts"]
    # Exact at zero. For positive counts, invert the Poisson lower-tail Chernoff bound.
    poisson_count_upper = (count + log_tail + math.sqrt(log_tail**2 + 2 * count * log_tail)
                           if count else log_tail)
    upper = (max(interval_upper, poisson_count_upper * 1000 / hours)
             if interval_upper is not None and hours else None)
    if observed is not None and observed > budget:
        status = "observed_rate_exceeds_budget"
    elif upper is None or upper > budget or report.get("independent_normal_groups", 0) < 2:
        status = "insufficient_evidence"
    else:
        status = "upper_bound_within_budget"
    return {
        "status": status,
        "budget_per_1000h": budget,
        "upper_per_1000h": upper,
        "normal_hours_needed_with_zero_alerts": minimum_hours,
    }


def _continuous_metrics(model: TrainedModel, episodes: list[Episode], budget: float,
                        profile: TransportProfile | None, max_vote_age_ns: int,
                        max_attack_gap_ratio: float = 0.0) -> dict:
    replay = _prepare_continuous(model, episodes, profile, max_vote_age_ns, max_attack_gap_ratio)
    return _summarize_continuous(replay, model.thresholds, budget, confidence=True)


def _prepare_continuous(model: TrainedModel | None, episodes: list[Episode], profile: TransportProfile | None,
                        max_vote_age_ns: int, max_attack_gap_ratio: float, *,
                        select_submissions: Callable[[Episode], Sequence[tuple[int, int]]] | None = None,
                        scorer: Scorer | None = None,
                        arrivals_by_connection: Mapping[tuple[str, str], Sequence[int | None]] | None = None,
                        ) -> ContinuousReplay:
    """Prepare delivered windows and their label intervals, with optional model scoring."""
    parts_by_connection = defaultdict(list)
    for index, episode in enumerate(episodes):
        parts_by_connection[episode.trace_id, episode.segment].append(index)

    if select_submissions is not None and profile is None:
        raise ValueError("buffered submissions require a transport profile")
    if arrivals_by_connection is not None and profile is not None:
        raise ValueError("shared replay arrivals replace per-connection transport")
    streams = []
    available_windows = 0
    for parts in parts_by_connection.values():
        parts.sort(key=lambda index: episodes[index].start)
        first = episodes[parts[0]]
        connection = first.connection
        if connection is None:
            raise ValueError("continuous replay requires the original recorded connection")
        stream = replace(first, attacks=connection.attacks, windows=connection.windows, delivery=None)
        available_windows += len(connection.windows)
        selected = select_submissions(stream) if select_submissions is not None else None
        streams.append(_with_delivery(stream, profile, selected) if profile is not None else stream)
    scores = [[0.0] * len(stream.windows) for stream in streams] if model is None else _scores(model, streams, scorer=scorer)
    streams, connection_scores, connection_times, transport = _delivered_signals(
        streams, scores, arrivals_by_connection=arrivals_by_connection,
    )
    if select_submissions is not None:
        transport["available_windows"] = available_windows
        transport["skipped_by_pacing"] = available_windows - transport["submitted_windows"]

    windows_by_part: list[list[Window]] = [[] for _ in episodes]
    scores_by_part: list[list[float]] = [[] for _ in episodes]
    times_by_part: list[list[int]] = [[] for _ in episodes]
    original_anchors = [{window.anchor for window in episode.windows} for episode in episodes]
    counts = Counter()
    connections = []
    has_delivery = profile is not None or arrivals_by_connection is not None
    vote_eligible_parts = set() if has_delivery or max_vote_age_ns or max_attack_gap_ratio else None

    for parts, stream, values, times in zip(parts_by_connection.values(), streams, connection_scores, connection_times,
                                            strict=True):
        assert stream.connection is not None
        reset_at = stream.connection.next_segment_at
        if reset_at is not None:
            keep = bisect_left(times, reset_at)
            counts["responses_after_recorded_reset"] += len(times) - keep
            stream = replace(stream, windows=stream.windows[:keep])
            values = values[:keep]
            times = times[:keep]
        bounds = [episodes[index].start for index in parts]
        owners = []
        for window, score, arrival in zip(stream.windows, values, times, strict=True):
            part = bisect_right(bounds, window.attack) - 1
            owner = parts[part] if part >= 0 and window.attack < episodes[parts[part]].end else None
            owners.append(owner)
            if owner is None:
                counts["unlabelled_scored_windows"] += 1
                continue
            windows_by_part[owner].append(window)
            scores_by_part[owner].append(score)
            times_by_part[owner].append(arrival)
            if window.anchor not in original_anchors[owner]:
                counts["scored_windows_crossing_annotation"] += 1

        attack_times, eligible = _vote_timing(stream, max_vote_age_ns, max_attack_gap_ratio)
        if vote_eligible_parts is not None:
            possible = eligible if eligible is not None else range(VOTE_WINDOW - 1, len(values))
            for index in possible:
                owner = owners[index]
                if owner is not None and fits_vote_age(attack_times, index, max_vote_age_ns):
                    vote_eligible_parts.add(owner)
        connections.append(ScoredConnection(stream, values, times, owners, attack_times, eligible))

    labelled = [replace(episode, windows=tuple(windows), delivery=None)
                for episode, windows in zip(episodes, windows_by_part, strict=True)]
    if transport:
        discarded = counts["responses_after_recorded_reset"]
        transport["delivered_windows"] -= discarded
        transport["discarded_after_recorded_reset"] = discarded
    return ContinuousReplay(labelled, connections, scores_by_part, times_by_part, counts, transport, max_vote_age_ns,
                            vote_eligible_parts)


def _continuous_alerts(replay: ContinuousReplay, thresholds: Thresholds, mean_threshold: float | None = None, *,
                       in_interval_positive_alerts: list[list[int]] | None = None,
                       rotation_coverage: int = 0,
                       ) -> tuple[list[list[int]], Counter]:
    counts = replay.counts.copy()
    alerts_by_part: list[list[int]] = [[] for _ in replay.parts]
    for connection in replay.connections:
        if mean_threshold is None:
            labels = [classify(value, thresholds) for value in connection.scores]
            if rotation_coverage:
                indices = covered_alert_times(labels, range(len(labels)),
                                              [window.anchor for window in connection.stream.windows], rotation_coverage,
                                              attack_times=connection.attack_times, max_vote_age_ns=replay.max_vote_age_ns,
                                              eligible_vote_ends=connection.eligible_vote_ends)
            else:
                indices = _alert_times(labels, range(len(labels)), attack_times=connection.attack_times,
                                       max_vote_age_ns=replay.max_vote_age_ns, eligible_vote_ends=connection.eligible_vote_ends)
            supports = [label is VerdictLabel.CHEAT_LIKE for label in labels]
        else:
            indices = threshold_alert_ends(mean_score_limits(
                connection.scores, attack_times=connection.attack_times, max_vote_age_ns=replay.max_vote_age_ns,
                eligible_vote_ends=connection.eligible_vote_ends,
            ), mean_threshold)
            supports = [value >= mean_threshold for value in connection.scores]
        _attribute_alerts(connection.stream, indices, supports, connection.times, connection.owners,
                          replay.parts, alerts_by_part, counts,
                          in_interval_positive_alerts=in_interval_positive_alerts)
    return alerts_by_part, counts


def _summarize_continuous(replay: ContinuousReplay, thresholds: Thresholds, budget: float, *, confidence: bool,
                          mean_threshold: float | None = None,
                          attributed: tuple[list[list[int]], Counter] | None = None) -> dict:
    alerts_by_part, counts = attributed if attributed is not None else _continuous_alerts(replay, thresholds, mean_threshold)
    metrics = _summarize(replay.parts, replay.scores_by_part, thresholds, confidence=confidence,
                         dispatch_times=replay.times_by_part, replayed_alerts=alerts_by_part)
    if confidence:
        metrics["false_alert_budget_evidence"] = _false_alert_evidence(metrics, budget)
    metrics["connection_segments"] = len(replay.connections)
    metrics["continuous_replay_counts"] = dict(counts)
    if replay.vote_eligible_parts is not None:
        totals = Counter(episode.label for episode in replay.parts)
        eligible = Counter(replay.parts[index].label for index in replay.vote_eligible_parts)
        metrics["vote_eligibility_by_label"] = {
            label: {"episodes": totals[label], "episodes_with_full_window": eligible[label]}
            for label in (LEGIT, CHEAT)
        }
    if replay.transport:
        metrics["transport"] = dict(replay.transport)
    return metrics


def _attribute_alerts(stream: Episode, indices: Iterable[int], supports: list[bool], times: list[int],
                      owners: list[int | None], episodes: list[Episode], alerts: list[list[int]],
                      counts: Counter, *, in_interval_positive_alerts: list[list[int]] | None = None) -> None:
    supporting = ((index, [slot for slot in range(index - VOTE_WINDOW + 1, index + 1) if supports[slot]])
                  for index in indices)
    _attribute_supported_alerts(stream, supporting, times, owners, episodes, alerts, counts,
                                in_interval_positive_alerts=in_interval_positive_alerts)


def _attribute_supported_alerts(stream: Episode, events: Iterable[tuple[int, Sequence[int]]], times: list[int],
                                owners: list[int | None], episodes: list[Episode], alerts: list[list[int]],
                                counts: Counter, *, in_interval_positive_alerts: list[list[int]] | None = None
                                ) -> None:
    assert stream.connection is not None
    normal_spans = stream.connection.normal_spans
    normal_starts = [start for start, _ in normal_spans]
    last_normal_alert = -5 * SECOND
    for index, supporting in events:
        at = times[index]
        owner = owners[index]
        cheat_owner = _cheat_support_owner(reversed(supporting), owners, episodes)
        if cheat_owner is not None:
            alerts[cheat_owner].append(at)
            if in_interval_positive_alerts is not None and any(
                owners[slot] == cheat_owner and _input_in_episode(stream.windows[slot], episodes[cheat_owner])
                for slot in supporting
            ):
                in_interval_positive_alerts[cheat_owner].append(at)
            if owner is not None and episodes[owner].label == LEGIT:
                counts["normal_trigger_with_labelled_cheat_support"] += 1
            if at >= episodes[cheat_owner].end:
                counts["positive_alerts_arriving_after_interval"] += 1
        elif owner is None:
            counts["unlabelled_trigger_without_labelled_cheat_support"] += 1
        elif episodes[owner].label == CHEAT:
            counts["positive_trigger_without_labelled_cheat_support"] += 1
        elif at - last_normal_alert >= 5 * SECOND:
            last_normal_alert = at
            alerts[owner].append(at)
            if all(_within_normal_span(stream.windows[slot], normal_spans, normal_starts) for slot in supporting):
                counts["false_alerts_with_only_labelled_normal_support"] += 1
            else:
                counts["false_alerts_with_unverified_support"] += 1


def _cheat_support_owner(supporting: Iterable[int], owners: list[int | None], episodes: list[Episode]) -> int | None:
    for slot in supporting:
        owner = owners[slot]
        if owner is not None and episodes[owner].label == CHEAT:
            return owner
    return None


def _input_in_episode(window: Window, episode: Episode) -> bool:
    return (window.first_rotation is not None and episode.start <= window.first_rotation
            and window.input_end < episode.end)


def _within_normal_span(window: Window, spans: Sequence[tuple[int, int]], starts: list[int]) -> bool:
    first = window.first_rotation if window.first_rotation is not None else window.attack
    position = bisect_right(starts, first) - 1
    return position >= 0 and window.input_end < spans[position][1]


@dataclass(frozen=True)
class _VoteUpdate:
    end: int
    owner: int | None
    activates: bool


def _vote_cutoff_changes(replay: ContinuousReplay, *, mean_scores: bool, zero_alert_budget: bool
                          ) -> tuple[dict[float, dict[int, list[_VoteUpdate]]], float]:
    """For each cutoff, record vote activation and changes to the attributed interval."""
    score_limits = mean_score_limits if mean_scores else alert_score_limits
    boundaries = [list(score_limits(
        connection.scores, attack_times=connection.attack_times, max_vote_age_ns=replay.max_vote_age_ns,
        eligible_vote_ends=connection.eligible_vote_ends,
    )) for connection in replay.connections]
    floor = 0.0
    if zero_alert_budget:
        for connection, ends in zip(replay.connections, boundaries, strict=True):
            if ends and all(owner is not None and replay.parts[owner].label == LEGIT for owner in connection.owners):
                if connection.times[ends[0][0]] >= 0:
                    # Any eligible vote in a wholly normal connection produces at least one false alert.
                    floor = max(floor, max(limit for _, limit in ends))
    if floor >= 1.0:
        return {}, floor

    changes: dict[float, dict[int, list[_VoteUpdate]]] = defaultdict(dict)
    changes[1.0] = {}
    for index, (connection, ends) in enumerate(zip(replay.connections, boundaries, strict=True)):
        owners = set(connection.owners)
        first_owner = connection.owners[0] if connection.owners else None
        only_one_positive = (not mean_scores and len(owners) == 1 and first_owner is not None
                             and replay.parts[first_owner].label == CHEAT)
        first_alert_floor = floor
        for end, limit in ends:
            if limit <= first_alert_floor:
                continue
            if only_one_positive:
                # Later votes at the same or lower cutoff cannot improve this episode's first alert.
                changes[limit].setdefault(index, []).append(_VoteUpdate(end, first_owner, activates=True))
                first_alert_floor = limit
                continue

            # At a fixed vote end, the newest qualifying cheat support owns the alert.
            # Visit only scores whose support can take precedence at some cutoff.
            owner = connection.owners[end]
            active_owner = owner if owner is not None and replay.parts[owner].label == LEGIT else None
            support_transitions = []
            newer_support = floor
            for slot in range(end, end - VOTE_WINDOW, -1):
                owner = connection.owners[slot]
                if owner is None or replay.parts[owner].label != CHEAT:
                    continue
                score = connection.scores[slot]
                if score >= limit:
                    active_owner = owner
                    break
                if score > newer_support:
                    support_transitions.append((score, owner))
                    newer_support = score
            changes[limit].setdefault(index, []).append(_VoteUpdate(end, active_owner, activates=True))
            for score, owner in reversed(support_transitions):
                if owner != active_owner:
                    changes[score].setdefault(index, []).append(_VoteUpdate(end, owner, activates=False))
                    active_owner = owner
    return changes, floor


@dataclass
class _CalibrationVotes:
    active: int = 0
    fired: list[int] = field(default_factory=list)
    owners: dict[int, int | None] = field(default_factory=dict)

    def update(self, updates: list[_VoteUpdate]) -> bool:
        changed_owner = False
        first_new_vote = None
        last_new_vote = -1
        for update in updates:
            end = update.end
            self.owners[end] = update.owner
            position = bisect_left(self.fired, end)
            if update.activates:
                self.active |= 1 << end
                if position == 0 or end - self.fired[position - 1] >= VOTE_WINDOW:
                    first_new_vote = end if first_new_vote is None else min(first_new_vote, end)
                    last_new_vote = max(last_new_vote, end)
            elif position < len(self.fired) and self.fired[position] == end:
                changed_owner = True
        if first_new_vote is None:
            return changed_owner

        prefix = bisect_left(self.fired, first_new_vote)
        next_vote = first_new_vote
        revised = []
        while remaining := self.active >> next_vote:
            end = next_vote + (remaining & -remaining).bit_length() - 1
            if end > last_new_vote:
                position = bisect_left(self.fired, end, lo=prefix)
                if position < len(self.fired) and self.fired[position] == end:
                    # The reset at this shared alert makes the remaining schedule identical.
                    self.fired[prefix:position] = revised
                    return True
            revised.append(end)
            next_vote = end + VOTE_WINDOW
        self.fired[prefix:] = revised
        return True


def _calibration_connection_outcome(connection: ScoredConnection, votes: _CalibrationVotes,
                                    episodes: list[Episode], *, normal_hours: float, budget: float
                                    ) -> tuple[int, dict[int, float]]:
    false_alerts = 0
    first_delays: dict[int, float] = {}
    last_normal_alert = -5 * SECOND
    for end in votes.fired:
        at = connection.times[end]
        owner = votes.owners[end]
        if owner is None:
            continue
        if episodes[owner].label == CHEAT:
            first_delays.setdefault(owner, (at - episodes[owner].attacks[0]) / SECOND)
        elif at - last_normal_alert >= 5 * SECOND:
            last_normal_alert = at
            false_alerts += 1
            if false_alerts / normal_hours * 1000 > budget:
                # This connection alone rules out the cutoff. Its remaining outcomes are irrelevant.
                return false_alerts, {}
    return false_alerts, first_delays


def _with_vote_cutoff(thresholds: Thresholds, cutoff: float) -> Thresholds:
    lower = min(thresholds.legit_like, math.nextafter(cutoff, 0.0))
    return Thresholds(cheat_like=cutoff, legit_like=lower)


def _continuous_vote_metrics(replay: ContinuousReplay, thresholds: Thresholds, budget: float, cutoff: float, *,
                             mean_scores: bool, confidence: bool) -> dict:
    if mean_scores:
        return _summarize_continuous(replay, thresholds, budget, confidence=confidence, mean_threshold=cutoff)
    return _summarize_continuous(replay, _with_vote_cutoff(thresholds, cutoff), budget, confidence=confidence)


@dataclass(frozen=True)
class _VoteCalibration:
    cutoff: float
    lower_exclusive: float
    upper_inclusive: float

    @property
    def midpoint(self) -> float:
        center = self.lower_exclusive + (self.upper_inclusive - self.lower_exclusive) / 2.0
        return max(math.nextafter(self.lower_exclusive, self.upper_inclusive), center)

    def band_report(self) -> dict[str, float]:
        return {
            "highest_cutoff": self.cutoff,
            "lower_exclusive": self.lower_exclusive,
            "upper_inclusive": self.upper_inclusive,
            "midpoint": self.midpoint,
        }


def _calibrated_vote_region(replay: ContinuousReplay, budget: float, *, mean_scores: bool = False
                            ) -> _VoteCalibration | None:
    """Find the highest optimal cutoff and the widest interval tied on replay metrics."""
    normal_seconds = 0.0
    positive_episodes = defaultdict(Counter)
    for episode in replay.parts:
        if episode.label == LEGIT:
            attacks = episode.connection.attacks if episode.connection else None
            normal_seconds += _combat_seconds(episode, attacks)
        else:
            positive_episodes[episode.cheat_type][episode.player.casefold()] += 1
    normal_hours = normal_seconds / 3600
    if not normal_hours:
        return None
    changes, floor = _vote_cutoff_changes(replay, mean_scores=mean_scores,
                                          zero_alert_budget=1 / normal_hours * 1000 > budget)
    votes = [_CalibrationVotes() for _ in replay.connections]
    outcomes: list[tuple[int, dict[int, float]]] = [(0, {}) for _ in replay.connections]
    timely = defaultdict(Counter)
    delays: dict[int, float] = {}
    false_alerts = 0
    best = None
    current = None
    widest = None
    interval_high = None
    for cutoff, lower in pairwise([*sorted(changes, reverse=True), floor]):
        changed = False
        for index, updates in changes[cutoff].items():
            if not votes[index].update(updates):
                continue
            previous_false, previous_delays = outcomes[index]
            current_false, current_delays = _calibration_connection_outcome(
                replay.connections[index], votes[index], replay.parts, normal_hours=normal_hours, budget=budget,
            )
            if (current_false, current_delays) == (previous_false, previous_delays):
                continue
            changed = True
            outcomes[index] = current_false, current_delays
            false_alerts += current_false - previous_false
            for owner, delay in previous_delays.items():
                del delays[owner]
                episode = replay.parts[owner]
                timely[episode.cheat_type][episode.player.casefold()] -= int(delay <= 30)
            for owner, delay in current_delays.items():
                delays[owner] = delay
                episode = replay.parts[owner]
                timely[episode.cheat_type][episode.player.casefold()] += int(delay <= 30)

        if changed or cutoff == 1.0:
            current = None
            if false_alerts / normal_hours * 1000 <= budget:
                recall = fmean(
                    fmean(timely[cheat_type][player] / total for player, total in players.items())
                    for cheat_type, players in positive_episodes.items()
                ) if positive_episodes else 0.0
                primary = recall, -false_alerts
                if best is None or primary >= best[:2]:
                    p95 = _alert_p95(list(delays.values()))
                    current = (*primary, -(p95 if p95 is not None else math.inf))

        if current is None or (best is not None and current < best):
            interval_high = None
        elif best is None or current > best:
            best = current
            widest = _VoteCalibration(cutoff, lower, cutoff)
            interval_high = cutoff
        else:
            assert widest is not None
            if interval_high is None:
                interval_high = cutoff
            # This state applies to (lower, cutoff], including a boundary with a tied score.
            if interval_high - lower > widest.upper_inclusive - widest.lower_exclusive:
                widest = _VoteCalibration(widest.cutoff, lower, interval_high)
    return widest


def _calibrated_vote_cutoff(replay: ContinuousReplay, budget: float, *, mean_scores: bool = False) -> float | None:
    region = _calibrated_vote_region(replay, budget, mean_scores=mean_scores)
    return region.cutoff if region is not None else None


def _retune_continuous(model: TrainedModel, replay: ContinuousReplay,
                       budget: float) -> tuple[TrainedModel, _VoteCalibration | None]:
    region = _calibrated_vote_region(replay, budget)
    if region is not None:
        model = with_thresholds(model, _with_vote_cutoff(model.thresholds, region.cutoff))
    return model, region


def _fit_continuous_threshold(model: TrainedModel, calibration: list[Episode], budget: float,
                              profile: TransportProfile | None, candidate: Candidate,
                              *, confidence: bool = False) -> tuple[TrainedModel, dict, str]:
    replay = _prepare_continuous(model, calibration, profile, candidate.max_vote_age_ns, candidate.max_attack_gap_ratio)
    model, region = _retune_continuous(model, replay, budget)
    result = _summarize_continuous(replay, model.thresholds, budget, confidence=confidence)
    if region is not None:
        result["optimal_cutoff_band"] = region.band_report()
    return model, result, "exact continuous vote and attribution boundaries"


def _fits_alert_budget(metrics: dict, budget: float) -> bool:
    rate = metrics["false_alerts_per_1000h"]
    return rate is not None and rate <= budget


def _fit_replay_candidate(training: list[Episode], calibration: list[Episode], candidate: Candidate,
                          budget: float, profile: TransportProfile | None) -> tuple[TrainedModel, dict]:
    initial, report = _fit_calibrated(training, calibration, candidate, budget)
    if candidate.rotation_coverage:
        report["evaluation_scope"] = "labelled intervals"
        return initial, report
    model, continuous, search = _fit_continuous_threshold(initial, calibration, budget, profile, candidate,
                                                         confidence=True)
    if model.thresholds != initial.thresholds:
        report["calibration"] = _summarize(calibration, _scores(model, calibration), model.thresholds,
                                          max_vote_age_ns=candidate.max_vote_age_ns,
                                          max_attack_gap_ratio=candidate.max_attack_gap_ratio)
    report["labelled_intervals"] = {"calibration": report["calibration"], "threshold_search": report["threshold_search"]}
    report["model_id"] = model.model_id
    report["evaluation_scope"] = "continuous connections"
    report["calibration"] = continuous
    report["calibration_budget_met"] = _fits_alert_budget(continuous, budget)
    report["threshold_search"] = search
    return model, report


def _transport_profile_report(profile: TransportProfile) -> dict:
    return {
        "scope": "per recorded connection segment",
        "response_ms": profile.response_ns / MILLISECOND,
        "timeout_ms": profile.timeout_ns / MILLISECOND,
        "batch_size": profile.batch_size,
        "maximum_batch_size": profile.batch_limit,
        "batch_wait_ms": profile.batch_wait_ns / MILLISECOND,
        "quota_samples": profile.quota_samples,
        "quota_window_seconds": profile.quota_window_seconds,
    }


def _budgeted_evidence_study(splits: dict[str, list[Episode]], profile: TransportProfile, budget: float,
                             max_vote_age_ns: int) -> dict:
    """Compare submission and vote rules on the same two scorers and held-out connections."""
    dataset = _dataset(splits["train"], V2_FEATURE_DIMENSIONS)
    temporal = train_model(dataset, MotionTrainer(temporal=True))
    compact = train_model(dataset, MotionTrainer())
    compact_predictor = predictor_from_artifact(compact.artifact)
    normals = _dataset([part for part in splits["train"] if part.label == LEGIT], V2_FEATURE_DIMENSIONS)
    normal_scores = score_batch(compact_predictor, [sample.features for sample in normals.samples])
    gate_limit = gate_threshold(normal_scores, player_weights(normals))

    def prepare(parts: list[Episode], mode: str) -> ContinuousReplay:
        def select(stream: Episode) -> list[tuple[int, int]]:
            digest = hashlib.blake2b(stream.player.casefold().encode("utf-8"), digest_size=8).digest()
            phase = PHASES_NS[int.from_bytes(digest, "big") % len(PHASES_NS)]
            flags = []
            if mode == "prioritized":
                values = score_batch(compact_predictor, [window.features for window in stream.windows])
                flags = [score >= gate_limit for score in values]
            return budgeted_submissions([window.ready for window in stream.windows], phase, mode, flags)

        return _prepare_continuous(temporal, parts, profile, max_vote_age_ns, 0.0, select_submissions=select)

    def metrics(replay: ContinuousReplay, cutoff: float, mean_scores: bool, delivery_p95: float | None) -> dict:
        result = _continuous_vote_metrics(replay, temporal.thresholds, budget, cutoff,
                                          mean_scores=mean_scores, confidence=True)
        result["window_delivery_ms_p95"] = delivery_p95
        return result

    def delivery_p95(replay: ContinuousReplay) -> float | None:
        return _alert_p95([(at - window.ready) / MILLISECOND for connection in replay.connections
                           for window, at in zip(connection.stream.windows, connection.times, strict=True)])

    modes = ("all", "spaced", "prioritized")
    rules = ("eight_of_ten", "mean")
    disabled_cutoff = math.nextafter(1.0, math.inf)
    results = {}
    for mode in modes:
        calibration = prepare(splits["calibration"], mode)
        p95 = delivery_p95(calibration)
        has_normal_vote = any(calibration.parts[index].label == LEGIT
                              for index in calibration.vote_eligible_parts or ())
        for rule in rules:
            mean_scores = rule == "mean"
            region = (_calibrated_vote_region(calibration, budget, mean_scores=mean_scores)
                      if has_normal_vote else None)
            cutoff = region.cutoff if region is not None else None
            enabled = cutoff is not None
            status = "voting_threshold_frozen"
            if cutoff is None:
                status = "no_feasible_vote_threshold" if has_normal_vote else "no_normal_vote_windows"
            result = metrics(calibration, cutoff if enabled else disabled_cutoff, mean_scores, p95)
            results[f"{mode}_{rule}"] = {
                "vote_threshold": cutoff,
                "optimal_cutoff_band": region.band_report() if region is not None else None,
                "alerts_enabled": enabled,
                "calibration_status": status,
                "calibration_budget_met": enabled and _fits_alert_budget(result, budget),
                "calibration": result,
            }

    for mode in modes:
        test = prepare(splits["test"], mode)
        p95 = delivery_p95(test)
        for rule in rules:
            result = results[f"{mode}_{rule}"]
            cutoff = result["vote_threshold"]
            result["test"] = metrics(test, cutoff if cutoff is not None else disabled_cutoff, rule == "mean", p95)

    return {
        "evaluation_scope": "continuous connections",
        "transport_profile": _transport_profile_report(profile),
        "window_budget_interval_ms": INTERVAL_NS // MILLISECOND,
        "max_buffer_ms": MAX_BUFFER_NS // MILLISECOND,
        "credit_phase_assignment": "stable hash of the player key",
        "credit_phases_ms": [phase // MILLISECOND for phase in PHASES_NS],
        "local_training_normal_score_percentile": GATE_PERCENTILE,
        "local_score_threshold": gate_limit,
        "local_model_id": compact.model_id,
        "cloud_model_id": temporal.model_id,
        "calibration_method": "exact continuous vote and attribution boundaries",
        "policies": results,
    }


def architecture_candidates() -> list[Candidate]:
    """Order candidates by model capacity for the one-standard-error rule."""
    trainers = available_trainers()
    shape = TemporalShapeTrainer()
    symmetric_16 = AmplitudeRegularizedTrainer(16.0, symmetric_pitch=True)
    candidates = [
        Candidate("v2-motion-logistic", 34, MotionTrainer()),
        Candidate("v2-motion-timed-logistic", 34, MotionTrainer(timing=True)),
        Candidate("v2-temporal-shape-logistic", 34, shape),
        Candidate("v2-temporal-shape-rotation-weighted", 34, shape, training_rotation_weight=0.5),
        Candidate("v2-temporal-shape-family-balanced", 34, shape,
                  training_rotation_weight=0.5, training_family_balance=True),
        Candidate("v2-temporal-symmetric-amplitude-regularized-64", 34,
                  AmplitudeRegularizedTrainer(64.0, symmetric_pitch=True)),
        Candidate("v2-temporal-symmetric-amplitude-regularized-16", 34, symmetric_16),
        Candidate("v2-temporal-symmetric-amplitude-16-rotation-weighted", 34, symmetric_16,
                  training_rotation_weight=0.5),
        Candidate("v2-temporal-logistic", 34, MotionTrainer(temporal=True)),
        Candidate("v2-temporal-amplitude-regularized-1", 34, AmplitudeRegularizedTrainer(1.0)),
        Candidate("v2-temporal-amplitude-regularized-4", 34, AmplitudeRegularizedTrainer(4.0)),
        Candidate("v1-logistic", 22, trainers["logistic"]),
        Candidate("v2-weighted-logistic", 34, WeightedLogisticTrainer()),
        Candidate("v2-logistic", 34, trainers["logistic"]),
    ]
    if "lightgbm" in trainers:
        candidates.extend([
            Candidate("v2-motion-lightgbm", 34, MotionTrainer(boosting=True)),
            Candidate("v2-temporal-lightgbm", 34, MotionTrainer(boosting=True, temporal=True)),
            Candidate("v2-lightgbm", 34, trainers["lightgbm"]),
        ])
    return candidates


def _validation_folds(groups: list[list[Episode]], seed: int) -> list[list[Episode]] | None:
    for count in (5, 4, 3):
        size, extra = divmod(len(groups), count)
        folds = _partition(groups, tuple(size + (i < extra) for i in range(count)), seed)
        if folds is not None:
            return folds
    return None


def _cheat_type_validation(folds: list[dict]) -> tuple[dict, float, float]:
    players = Counter()
    recalls = Counter()
    for fold in folds:
        for name, cohort in fold["cheat_types"].items():
            players[name] += cohort["players"]
            recalls[name] += cohort["players"] * cohort["player_macro_recall_at_30s"]
    by_type = {name: {"players": total, "player_macro_recall_at_30s": recalls[name] / total}
               for name, total in sorted(players.items())}
    mean = fmean(row["player_macro_recall_at_30s"] for row in by_type.values())

    # Fold mass is the share of the type-balanced estimate contributed by the fold.
    # This is a selection heuristic because the fitted models share development data.
    weights_and_recalls = []
    for fold in folds:
        weights = {name: cohort["players"] / (len(players) * players[name])
                   for name, cohort in fold["cheat_types"].items()}
        mass = math.fsum(weights.values())
        fold_recall = math.fsum(weight * fold["cheat_types"][name]["player_macro_recall_at_30s"]
                                for name, weight in weights.items()) / mass
        weights_and_recalls.append((mass, fold_recall))
    squared_mass = math.fsum(mass**2 for mass, _ in weights_and_recalls)
    variation = math.fsum((mass * (recall - mean))**2 for mass, recall in weights_and_recalls)
    return by_type, mean, math.sqrt(variation / (1 - squared_mass))


def select_architecture(training: list[Episode], candidates: list[Candidate], seed: int,
                        budget: float, *, continuous: bool = False,
                        profile: TransportProfile | None = None) -> tuple[Candidate, dict]:
    scope = "continuous connections" if continuous else "labelled intervals"
    folds = _validation_folds(_groups(training, by_server=True), seed) if all(
        episode.server for episode in training
    ) else None
    grouping = "server, player and match"
    if folds is None:
        folds = _validation_folds(_groups(training), seed)
        grouping = "player and match"

    if folds is None:
        return candidates[0], {"method": "predefined baseline", "reason": "insufficient independent training folds",
                               "evaluation_scope": scope}

    results_by_candidate: dict[str, list[dict]] = {candidate.name: [] for candidate in candidates}
    for index, validation in enumerate(folds):
        calibration_index = (index + 1) % len(folds)
        calibration_set = folds[calibration_index]
        fitting = [episode for i, fold in enumerate(folds)
                   if i not in (index, calibration_index) for episode in fold]
        scored_models = {}
        for candidate in candidates:
            key = (id(candidate.trainer), candidate.width, candidate.training_rotation_weight,
                   candidate.training_family_balance)
            if key not in scored_models:
                raw = _fit_candidate_model(fitting, candidate, calibration_set)
                scored_models[key] = (raw, _scores(raw, calibration_set),
                                      [] if continuous else _scores(raw, validation))
            raw, calibration_scores, validation_scores = scored_models[key]
            model, calibration = _calibrate(raw, calibration_set, calibration_scores,
                                            budget, candidate.rotation_coverage, candidate.max_vote_age_ns,
                                            candidate.max_attack_gap_ratio)
            if continuous:
                model, calibration_metrics, _ = _fit_continuous_threshold(
                    model, calibration_set, budget, profile, candidate,
                )
                validation_replay = _prepare_continuous(
                    model, validation, profile, candidate.max_vote_age_ns, candidate.max_attack_gap_ratio,
                )
                metrics = _summarize_continuous(validation_replay, model.thresholds, budget, confidence=False)
                calibration_ok = _fits_alert_budget(calibration_metrics, budget)
            else:
                metrics = _summarize(validation, validation_scores, model.thresholds,
                                     rotation_coverage=candidate.rotation_coverage,
                                     max_vote_age_ns=candidate.max_vote_age_ns,
                                     max_attack_gap_ratio=candidate.max_attack_gap_ratio)
                calibration_ok = calibration["calibration_budget_met"]
            results_by_candidate[candidate.name].append({
                "calibration_budget_met": calibration_ok,
                "false_alerts_per_1000h": metrics["false_alerts_per_1000h"],
                "player_macro_recall_at_30s": metrics["player_macro_recall_at_30s"],
                "restricted_mean_delay_at_30s": metrics["restricted_mean_delay_at_30s"],
                "first_alert_seconds_p95": metrics["first_alert_seconds_p95"],
                "vote_eligibility_by_label": metrics.get("vote_eligibility_by_label"),
                "cheat_types": {name: {"players": cohort["players"],
                                       "player_macro_recall_at_30s": cohort["player_macro_recall_at_30s"]}
                                for name, cohort in metrics["cheat_types"].items()},
            })

    runs = {}
    for candidate in candidates:
        results = results_by_candidate[candidate.name]
        recalls = [row["player_macro_recall_at_30s"] for row in results]
        by_type, balanced_recall, balanced_error = _cheat_type_validation(results)
        runs[candidate.name] = {
            "folds": results,
            "budget_met_in_every_fold": all(
                row["calibration_budget_met"] and row["false_alerts_per_1000h"] is not None
                and row["false_alerts_per_1000h"] <= budget for row in results
            ),
            "mean_recall_at_30s": fmean(recalls),
            "standard_error": stdev(recalls) / math.sqrt(len(recalls)),
            "minimum_fold_recall_at_30s": min(recalls),
            "cheat_types": by_type,
            "cheat_type_balanced_recall_at_30s": balanced_recall,
            "cheat_type_balanced_standard_error": balanced_error,
            "minimum_cheat_type_recall_at_30s": min(row["player_macro_recall_at_30s"] for row in by_type.values()),
            "mean_restricted_delay_at_30s_seconds": fmean(row["restricted_mean_delay_at_30s"] for row in results),
            "maximum_fold_false_alerts_per_1000h": max(
                (row["false_alerts_per_1000h"] for row in results if row["false_alerts_per_1000h"] is not None),
                default=None,
            ),
            "maximum_fold_first_alert_p95_seconds": max(
                (row["first_alert_seconds_p95"] for row in results if row["first_alert_seconds_p95"] is not None),
                default=None,
            ),
        }

    balanced = len(runs[candidates[0].name]["cheat_types"]) > 1
    recall_metric = "cheat_type_balanced_recall_at_30s" if balanced else "mean_recall_at_30s"
    error_metric = "cheat_type_balanced_standard_error" if balanced else "standard_error"
    feasible = [candidate for candidate in candidates if runs[candidate.name]["budget_met_in_every_fold"]]
    pareto = _pareto_candidates(feasible, runs, balanced=balanced)
    detail = {
        "grouping": grouping,
        "evaluation_scope": scope,
        "validation_groups": [sorted({episode.trace_id for episode in fold}) for fold in folds],
        "candidates": runs,
        "pareto_candidates": pareto,
        "selection_recall_metric": recall_metric,
    }
    if not feasible:
        return candidates[0], {**detail, "method": "predefined baseline", "reason": "validation false-alert budget unmet"}
    if any(candidate.rotation_coverage for candidate in candidates):
        feasible = [candidate for candidate in feasible if candidate.name in pareto]
    best = max(feasible, key=lambda candidate: runs[candidate.name][recall_metric])
    best_result = runs[best.name]
    if best_result[recall_metric] == 0:
        return candidates[0], {**detail, "method": "predefined baseline", "reason": "no detections at the validation budget"}
    cut = best_result[recall_metric] - best_result[error_metric]
    within_band = [candidate for candidate in feasible if runs[candidate.name][recall_metric] >= cut]
    selected = (max(within_band, key=lambda candidate: runs[candidate.name]["minimum_cheat_type_recall_at_30s"])
                if balanced else within_band[0])
    return selected, {**detail, "method": "grouped validation with one standard error",
                      "highest_mean_candidate": best.name, "recall_cutoff": cut}


def _pareto_candidates(feasible: list[Candidate], runs: dict, *, balanced: bool) -> list[str]:
    values: dict[str, tuple[float, ...]] = {}
    for candidate in feasible:
        metrics = runs[candidate.name]
        delay = metrics["maximum_fold_first_alert_p95_seconds"]
        if balanced:
            recall = (-metrics["cheat_type_balanced_recall_at_30s"], -metrics["minimum_cheat_type_recall_at_30s"])
        else:
            recall = (-metrics["mean_recall_at_30s"],)
        values[candidate.name] = (*recall, metrics["maximum_fold_false_alerts_per_1000h"],
                                  delay if delay is not None else math.inf)
    return [
        name for name, measures in values.items()
        if not any(
            other != measures and all(left <= right for left, right in zip(other, measures, strict=True))
            for other in values.values()
        )
    ]


def legacy_v1(path: Path, tenant: str, seed: int) -> dict:
    """Compare held-out window scores when the original combat timeline was not saved."""
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as database:
        columns = {row[1] for row in database.execute("PRAGMA table_info(recording_sessions)")}
        version_filter = " AND r.feature_version = 1" if "feature_version" in columns else ""
        rows = database.execute(
            "SELECT s.player_name, r.server_id, r.session_id, r.label, s.features"
            " FROM samples s JOIN recording_sessions r"
            " ON r.tenant_id = s.tenant_id AND r.session_id = s.session_id"
            " WHERE r.tenant_id = ? AND r.label IN ('cheat', 'legit')" + version_filter
            + " ORDER BY s.sample_id", (tenant,),
        ).fetchall()
    groups = defaultdict(list)
    for player, server, session, label, features in rows:
        values = tuple(json.loads(features))
        if len(values) != 22 or not all(math.isfinite(value) for value in values):
            continue
        groups[(player, server, session, label)].append(Window(0, 0, values))
    episodes = [
        Episode(session, f"{server}/{player.casefold()}", session, player, 0, 0, label, "", (), tuple(windows))
        for (player, server, session, label), windows in groups.items()
    ]
    splits = split_episodes(episodes, seed)
    test = _dataset(splits["test"], 22)
    reports = {}
    for name, trainer in available_trainers().items():
        trained = train_model(_dataset(splits["train"], 22), trainer, _dataset(splits["calibration"], 22))
        scores = score_batch(predictor_from_artifact(trained.artifact), [sample.features for sample in test.samples])
        counts = {LEGIT: Counter(), CHEAT: Counter()}
        for sample, score in zip(test.samples, scores, strict=True):
            counts[sample.label][classify(score, trained.thresholds).value] += 1
        reports[name] = {"model_id": trained.model_id, "test_verdicts_by_label": counts}
    return {"tenant": tenant, "seed": seed, "grouping": "server/player name and recording", "runs": reports}


def _audit_frozen_captures(identities: list[CaptureIdentity], references: Sequence[Path], *,
                           reference_snapshots: Sequence[tuple[str, list[CaptureIdentity]]] = ()) -> dict:
    signatures = {}
    for identity in identities:
        if identity.input_sha256 is not None:
            original = signatures.setdefault(identity.input_sha256, identity.capture_id)
            if original != identity.capture_id:
                raise ValueError(f"evaluation captures {original!r} and {identity.capture_id!r} "
                                 "share a rotation and attack stream")

    known: dict[tuple[str, str], str] = {}
    reference_metadata = []
    snapshots = list(reference_snapshots)
    for manifest in references:
        content = manifest.read_bytes()
        loaded = [_capture_identity(trace, entry)
                  for trace, entry, _ in _manifest_recordings(manifest, manifest_bytes=content)]
        snapshots.append((hashlib.sha256(content).hexdigest(), loaded))
    for digest, captures in snapshots:
        for identity in captures:
            for key in identity.keys():
                known.setdefault(key, identity.capture_id)
        reference_metadata.append({"manifest_sha256": digest, "recordings": len(captures)})
    for identity in identities:
        for key in identity.keys():
            if key in known:
                raise ValueError(f"evaluation capture {identity.capture_id!r} overlaps reference capture "
                                 f"{known[key]!r} by {key[0]}")
    return {"status": "disjoint_from_supplied_references" if known else "reference_not_supplied",
            "reference_manifests": reference_metadata, "evaluation_recordings": len(identities)}


def _score_frozen_artifact(path: Path, episodes: list[Episode], profile: TransportProfile | None,
                           max_vote_age_ns: int, budget: float, rotation_coverage: int = 0) -> tuple[dict, list[list[int]]]:
    content = path.read_bytes()
    model = read_artifact(json.loads(content))
    version = 1 if model.feature_dimensions == FEATURE_DIMENSIONS else 2
    snapshot = Deployments._validate(model, version, 0)
    replay = _prepare_continuous(model, episodes, profile, max_vote_age_ns, 0.0, scorer=snapshot.scorer)
    if rotation_coverage:
        eligible_parts = set()
        for connection in replay.connections:
            ends = covered_alert_times(
                [VerdictLabel.CHEAT_LIKE] * len(connection.scores), range(len(connection.scores)),
                [window.anchor for window in connection.stream.windows], rotation_coverage,
                attack_times=connection.attack_times, max_vote_age_ns=max_vote_age_ns,
                eligible_vote_ends=connection.eligible_vote_ends, reset_after_alert=False,
            )
            eligible_parts.update(connection.owners[index] for index in ends if connection.owners[index] is not None)
        replay = replace(replay, vote_eligible_parts=eligible_parts)
    attributed = _continuous_alerts(replay, model.thresholds, rotation_coverage=rotation_coverage)
    metrics = _summarize_continuous(replay, model.thresholds, budget, confidence=True, attributed=attributed)
    return {
        "artifact_sha256": hashlib.sha256(content).hexdigest(),
        "model_id": model.model_id,
        "dataset_id": model.dataset_id,
        "calibration_id": model.calibration_id,
        "feature_version": version,
        "thresholds": model.thresholds.model_dump(),
        "test": metrics,
    }, attributed[0]


def _frozen_evaluation(args: argparse.Namespace, profile: TransportProfile | None,
                       anchor_timeout_ns: int | None) -> dict:
    captures: dict[str, str] = {}
    identities: list[CaptureIdentity] = []
    episodes = load_manifest(args.manifest, captures, anchor_timeout_ns, identities=identities)
    if not episodes:
        raise ValueError("the evaluation manifest has no labelled combat exposure")
    independence = _audit_frozen_captures(identities, args.reference_manifest)
    vote_age_ns = args.max_vote_age_ms * MILLISECOND
    candidate, candidate_alerts = _score_frozen_artifact(
        args.frozen_model, episodes, profile, vote_age_ns, args.false_alert_budget, args.min_vote_rotations,
    )
    report = {
        "evaluation_scope": "continuous connections",
        "manifest_sha256": hashlib.sha256(args.manifest.read_bytes()).hexdigest(),
        "capture_sha256": captures,
        "capture_independence": independence,
        "servers": sorted({episode.server for episode in episodes if episode.server is not None}),
        "false_alert_budget_per_1000h": args.false_alert_budget,
        "voting": {"window_size": VOTE_WINDOW, "minimum_cheat_votes": CHEAT_VOTES,
                   "max_vote_age_ms": args.max_vote_age_ms, "min_vote_rotations": args.min_vote_rotations},
        "candidate": candidate,
    }
    if profile is not None:
        report["transport_profile"] = _transport_profile_report(profile)
    if args.frozen_baseline is not None:
        baseline, baseline_alerts = _score_frozen_artifact(
            args.frozen_baseline, episodes, profile, vote_age_ns, args.false_alert_budget, args.min_vote_rotations,
        )
        report["baseline"] = baseline
        report["paired_test_comparison"] = _paired_comparison(episodes, baseline_alerts, candidate_alerts, args.seed)
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--manifest", type=Path)
    inputs.add_argument("--legacy-db", type=Path)
    parser.add_argument("--tenant")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--seed", type=int, default=0)
    parser.add_argument("--false-alert-budget", type=float, default=1.0)
    parser.add_argument("--frozen-model", type=Path, help="evaluate an existing artifact on the supplied test manifest")
    parser.add_argument("--frozen-baseline", type=Path, help="pair the frozen model with an existing baseline artifact")
    parser.add_argument("--reference-manifest", type=Path, action="append", default=[],
                        help="manifests used for fitting, calibration or exploration to check for overlap")
    parser.add_argument("--holdout-server")
    parser.add_argument("--holdout-cheat-type")
    parser.add_argument("--holdout-since", help="first test recording time, as an ISO-8601 timestamp with a time zone")
    parser.add_argument("--baseline-architecture",
                        help="compare the selected architecture with a named baseline on the same held-out recordings")
    parser.add_argument("--compare-evidence", action="store_true")
    parser.add_argument("--compare-budgeted-evidence", action="store_true",
                        help="compare causal submission policies and score aggregation on held-out recordings")
    parser.add_argument("--max-vote-age-ms", type=int, default=0)
    parser.add_argument("--min-vote-rotations", type=int, default=0,
                        help="require fresh rotation coverage when scoring a frozen model")
    parser.add_argument("--inference-rtt-ms", type=float)
    parser.add_argument("--inference-timeout-ms", type=int)
    parser.add_argument("--inference-batch-size", type=int)
    parser.add_argument("--inference-max-batch-size", type=int)
    parser.add_argument("--inference-batch-wait-ms", type=int)
    parser.add_argument("--inference-quota-samples", type=int, help="accepted samples per quota window (0 is unlimited)")
    parser.add_argument("--inference-quota-window-seconds", type=float, help="quota window length (default: 60)")
    args = parser.parse_args()
    if not math.isfinite(args.false_alert_budget) or args.false_alert_budget < 0:
        parser.error("false alert budget must be nonnegative")
    if args.max_vote_age_ms < 0:
        parser.error("maximum vote age must be nonnegative")
    if args.min_vote_rotations < 0:
        parser.error("minimum vote rotations must be nonnegative")
    if args.min_vote_rotations and args.frozen_model is None:
        parser.error("--min-vote-rotations requires --frozen-model")
    holdout_since_ns = None
    if args.holdout_since is not None:
        if args.manifest is None:
            parser.error("--holdout-since requires --manifest")
        try:
            holdout_since_ns = _timestamp_ns(args.holdout_since)
        except ValueError as error:
            parser.error(str(error))
    if args.frozen_model is None and (args.frozen_baseline is not None or args.reference_manifest):
        parser.error("--frozen-baseline and --reference-manifest require --frozen-model")
    if args.frozen_model is not None:
        if args.manifest is None:
            parser.error("--frozen-model requires --manifest")
        if (holdout_since_ns is not None or args.holdout_server is not None or args.holdout_cheat_type is not None
                or args.baseline_architecture is not None
                or args.compare_evidence or args.compare_budgeted_evidence):
            parser.error("--frozen-model takes a fixed test manifest and an optional --frozen-baseline")
    if args.inference_rtt_ms is not None and (not math.isfinite(args.inference_rtt_ms) or args.inference_rtt_ms < 0):
        parser.error("inference RTT must be a finite nonnegative number")
    if args.inference_timeout_ms is not None and args.inference_timeout_ms <= 0:
        parser.error("inference timeout must be positive")
    if args.inference_batch_size is not None and args.inference_batch_size <= 0:
        parser.error("inference batch size must be positive")
    if args.inference_max_batch_size is not None and args.inference_max_batch_size <= 0:
        parser.error("inference maximum batch size must be positive")
    if args.inference_batch_wait_ms is not None and args.inference_batch_wait_ms < 0:
        parser.error("inference batch wait must be nonnegative")
    if args.inference_quota_samples is not None and args.inference_quota_samples < 0:
        parser.error("inference quota must be nonnegative")
    quota_window = args.inference_quota_window_seconds
    if quota_window is not None and (not math.isfinite(quota_window) or quota_window <= 0):
        parser.error("inference quota window must be finite and positive")
    transport_requested = any(value is not None for value in (
        args.inference_rtt_ms, args.inference_timeout_ms, args.inference_batch_size, args.inference_max_batch_size,
        args.inference_batch_wait_ms, args.inference_quota_samples, quota_window,
    ))
    if args.legacy_db is not None:
        if not args.tenant:
            parser.error("--legacy-db requires --tenant")
        if args.holdout_server is not None:
            parser.error("--holdout-server requires --manifest")
        if args.holdout_cheat_type is not None:
            parser.error("--holdout-cheat-type requires --manifest")
        if args.baseline_architecture is not None:
            parser.error("--baseline-architecture requires --manifest")
        if args.compare_evidence:
            parser.error("--compare-evidence requires --manifest")
        if args.compare_budgeted_evidence:
            parser.error("--compare-budgeted-evidence requires --manifest")
        if args.max_vote_age_ms:
            parser.error("--max-vote-age-ms requires --manifest")
        if transport_requested:
            parser.error("inference transport replay requires --manifest")
        report = legacy_v1(args.legacy_db, args.tenant, args.seed)
        args.out.mkdir(parents=True, exist_ok=True)
        (args.out / "legacy-window-report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
        return

    transport_profile = None
    if transport_requested:
        fraction, whole_ms = math.modf(args.inference_rtt_ms or 0)
        transport_profile = TransportProfile(
            response_ns=int(whole_ms) * MILLISECOND + int(fraction * MILLISECOND),
            timeout_ns=(args.inference_timeout_ms or 2000) * MILLISECOND,
            batch_size=args.inference_batch_size or 8,
            maximum_batch_size=args.inference_max_batch_size,
            batch_wait_ns=(DEFAULT_BATCH_WAIT_NS if args.inference_batch_wait_ms is None
                           else args.inference_batch_wait_ms * MILLISECOND),
            quota_samples=args.inference_quota_samples or 0,
            quota_window_seconds=DEFAULT_QUOTA_WINDOW_SECONDS if quota_window is None else quota_window,
        )
    anchor_timeout_ns = args.inference_timeout_ms * MILLISECOND if args.inference_timeout_ms is not None else None
    if args.frozen_model is not None:
        try:
            report = _frozen_evaluation(args, transport_profile, anchor_timeout_ns)
        except (ValueError, KeyError, OSError) as error:
            parser.error(str(error))
        args.out.mkdir(parents=True, exist_ok=True)
        (args.out / "frozen-report.json").write_text(json.dumps(report, indent=2, allow_nan=False), encoding="utf-8")
        return

    candidates = [replace(candidate, max_vote_age_ns=args.max_vote_age_ms * MILLISECOND)
                  for candidate in architecture_candidates()]
    baseline = None
    if args.baseline_architecture is not None:
        baseline = next((candidate for candidate in candidates if candidate.name == args.baseline_architecture), None)
        if baseline is None:
            available = ", ".join(candidate.name for candidate in candidates)
            parser.error(f"unknown baseline architecture {args.baseline_architecture!r}; available: {available}")
    captures: dict[str, str] = {}
    episodes = load_manifest(args.manifest, captures, anchor_timeout_ns)
    if transport_profile is not None:
        episodes = [_with_delivery(episode, transport_profile) for episode in episodes]
    splits = split_episodes(episodes, args.seed, args.holdout_server, holdout_cheat_type=args.holdout_cheat_type,
                            holdout_since_ns=holdout_since_ns)
    args.out.mkdir(parents=True, exist_ok=True)
    selected, selection = select_architecture(splits["train"], candidates, args.seed, args.false_alert_budget,
                                              continuous=True, profile=transport_profile)
    if args.compare_evidence:
        variants = [replace(selected, name="existing-votes")]
        variants.extend(replace(selected, name=f"rotations-{coverage}", rotation_coverage=coverage, max_vote_age_ns=0)
                        for coverage in (2 * ROTATIONS_PER_WINDOW, 3 * ROTATIONS_PER_WINDOW, 4 * ROTATIONS_PER_WINDOW))
        ages = (0, *VOTE_AGE_STUDY_MS)
        variants.extend(replace(selected, name=f"vote-age-{age}-ms", max_vote_age_ns=age * MILLISECOND)
                        for age in ages if age != args.max_vote_age_ms)
        variants.append(replace(selected, name=f"attack-gap-ratio-{ATTACK_GAP_STUDY_RATIO}", max_vote_age_ns=0,
                                max_attack_gap_ratio=ATTACK_GAP_STUDY_RATIO))
        evidence_candidate, evidence_selection = select_architecture(
            splits["train"], variants, args.seed, args.false_alert_budget,
        )
    report = {
        "manifest_sha256": hashlib.sha256(args.manifest.read_bytes()).hexdigest(),
        "capture_sha256": captures,
        "seed": args.seed,
        "false_alert_budget_per_1000h": args.false_alert_budget,
        "max_vote_age_ms": args.max_vote_age_ms,
        "holdout_server": args.holdout_server,
        "holdout_cheat_type": args.holdout_cheat_type,
        "excluded_episodes": len(episodes) - sum(map(len, splits.values())),
        "splits": {name: sorted({episode.trace_id for episode in episodes}) for name, episodes in splits.items()},
        "selected_architecture": selected.name,
        "model_selection": selection,
        "runs": {},
    }
    if holdout_since_ns is not None:
        report["holdout_since"] = args.holdout_since
        report["episodes_without_recorded_at"] = sum(episode.recorded_ns is None for episode in episodes)
        report["episodes_from_recordings_crossing_cutoff"] = sum(
            episode.recorded_ns is not None and episode.recorded_ns[0] < holdout_since_ns < episode.recorded_ns[1]
            for episode in episodes
        )
    if transport_profile is not None:
        report["transport_profile"] = {
            **_transport_profile_report(transport_profile),
            "labelled_intervals_scope": "per recorded episode",
        }
    paired_alerts: dict[str, list[list[int]]] = {}
    for candidate in candidates:
        model, result = _fit_replay_candidate(
            splits["train"], splits["calibration"], candidate, args.false_alert_budget, transport_profile,
        )
        (args.out / f"{candidate.name}.json").write_bytes(artifact_bytes(model))
        if candidate == selected:
            result["labelled_intervals"]["test"] = _test_metrics(
                model, splits["test"], args.false_alert_budget, max_vote_age_ns=selected.max_vote_age_ns,
            )
            (args.out / "selected-model.json").write_bytes(artifact_bytes(model))
        if candidate == selected or candidate == baseline:
            test = _prepare_continuous(model, splits["test"], transport_profile, candidate.max_vote_age_ns,
                                       candidate.max_attack_gap_ratio)
            attributed = _continuous_alerts(test, model.thresholds)
            result["test"] = _summarize_continuous(test, model.thresholds, args.false_alert_budget,
                                                   confidence=True, attributed=attributed)
            if baseline is not None:
                paired_alerts[candidate.name] = attributed[0]
        report["runs"][candidate.name] = result
    if baseline is not None:
        baseline_alerts, selected_alerts = paired_alerts[baseline.name], paired_alerts[selected.name]
        report["paired_test_comparison"] = {
            "baseline_architecture": baseline.name,
            "candidate_architecture": selected.name,
            **_paired_comparison(splits["test"], baseline_alerts, selected_alerts, args.seed),
        }
        if args.holdout_cheat_type is not None:
            report["paired_target_cheat_type_comparison"] = {
                "cheat_type": args.holdout_cheat_type,
                "baseline_architecture": baseline.name,
                "candidate_architecture": selected.name,
                **_paired_comparison(splits["test"], baseline_alerts, selected_alerts, args.seed,
                                     cheat_type=args.holdout_cheat_type),
            }
    if args.compare_evidence:
        if evidence_candidate.name != "existing-votes":
            model, evidence = _fit_replay_candidate(
                splits["train"], splits["calibration"], evidence_candidate, args.false_alert_budget, transport_profile,
            )
            isolated_test = _test_metrics(
                model, splits["test"], args.false_alert_budget, evidence_candidate.rotation_coverage,
                evidence_candidate.max_vote_age_ns, evidence_candidate.max_attack_gap_ratio,
            )
            evidence["thresholds"] = model.thresholds.model_dump()
            if evidence_candidate.rotation_coverage:
                evidence["test"] = isolated_test
            else:
                evidence["labelled_intervals"]["test"] = isolated_test
                evidence["test"] = _continuous_metrics(
                    model, splits["test"], args.false_alert_budget, transport_profile,
                    evidence_candidate.max_vote_age_ns, evidence_candidate.max_attack_gap_ratio,
                )
        else:
            evidence = report["runs"][selected.name]
        report["evidence_study"] = {
            "policy": evidence_candidate.name,
            "minimum_covered_rotations": evidence_candidate.rotation_coverage,
            "max_vote_age_ms": evidence_candidate.max_vote_age_ns // MILLISECOND,
            "maximum_attack_gap_ratio": evidence_candidate.max_attack_gap_ratio,
            "selection": evidence_selection,
            "result": evidence,
        }
    if args.compare_budgeted_evidence:
        report["budgeted_evidence_study"] = _budgeted_evidence_study(
            splits, transport_profile or TransportProfile(response_ns=0), args.false_alert_budget,
            args.max_vote_age_ms * MILLISECOND,
        )
    (args.out / "report.json").write_text(json.dumps(report, indent=2, allow_nan=False), encoding="utf-8")


if __name__ == "__main__":
    main()
