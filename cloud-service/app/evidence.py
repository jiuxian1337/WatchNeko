"""Replay policies for aggregating window verdicts."""

import math
from bisect import bisect_left, bisect_right
from collections import deque
from itertools import repeat
from statistics import median
from typing import Generator, Iterator, Sequence

from app.schemas import VerdictLabel

VOTE_WINDOW = 10
CHEAT_VOTES = 8
ROTATIONS_PER_WINDOW = 11


def fits_vote_age(attack_times: Sequence[int], index: int, max_vote_age_ns: int) -> bool:
    return not max_vote_age_ns or attack_times[index] - attack_times[index - VOTE_WINDOW + 1] <= max_vote_age_ns


def mean_score_limits(scores: Sequence[float], *, attack_times: Sequence[int] = (),
                      max_vote_age_ns: int = 0, eligible_vote_ends: set[int] | None = None) -> Iterator[tuple[int, float]]:
    for index in range(VOTE_WINDOW - 1, len(scores)):
        if ((eligible_vote_ends is None or index in eligible_vote_ends)
                and fits_vote_age(attack_times, index, max_vote_age_ns)):
            yield index, sum(scores[index - VOTE_WINDOW + 1:index + 1]) / VOTE_WINDOW


def threshold_alert_ends(limits: Iterator[tuple[int, float]], threshold: float) -> Iterator[int]:
    """Apply a score threshold and wait for fresh evidence after every alert."""
    next_full = VOTE_WINDOW - 1
    for index, value in limits:
        if index >= next_full and value >= threshold:
            yield index
            next_full = index + VOTE_WINDOW


def decaying_cusum(increments: Sequence[float], attack_times: Sequence[int], *, half_life: int,
                   max_age_ns: int, decay_positions: Sequence[int] | None = None, max_decay_age: int | None = None,
                   cutoff: float = math.inf, cutoff_by_window: Sequence[float] | None = None
                   ) -> Generator[tuple[int, int, float], bool | None, None]:
    """Yield each end, best suffix start, and sum. Send True to reset after the yielded end."""
    if (min(half_life, max_age_ns) <= 0 or (max_decay_age is not None and max_decay_age <= 0)
            or not 0 < cutoff or (cutoff_by_window is not None and any(not 0 < value for value in cutoff_by_window))):
        raise ValueError("CUSUM requires positive duration and cutoff")
    positions = attack_times if decay_positions is None else decay_positions
    age_limit = math.inf if max_decay_age is None else max_decay_age
    minima: deque[tuple[int, int, int, float]] = deque()
    prefix = 0.0
    previous_attack = attack_times[0] if attack_times else 0
    previous_position = positions[0] if positions else 0
    limits = repeat(cutoff, len(increments)) if cutoff_by_window is None else cutoff_by_window
    for index, (increment, attack, position, limit) in enumerate(zip(increments, attack_times, positions, limits, strict=True)):
        if attack < previous_attack or position < previous_position:
            raise ValueError("CUSUM requires ordered attacks and decay positions")
        while minima and (attack - minima[0][0] > max_age_ns or position - minima[0][1] > age_limit):
            minima.popleft()
        prefix = prefix * math.exp2((previous_position - position) / half_life) if minima else 0.0
        previous_attack, previous_position = attack, position

        # At a common time, the least decayed prefix gives the largest suffix sum.
        # A newer, smaller prefix dominates an older one throughout the remaining horizon.
        while minima:
            _, stored_position, _, value = minima[-1]
            if value * math.exp2((stored_position - position) / half_life) < prefix:
                break
            minima.pop()
        minima.append((attack, position, index, prefix))
        _, stored_position, start, value = minima[0]
        previous_evidence = prefix - value * math.exp2((stored_position - position) / half_life)
        evidence = max(0.0, previous_evidence + increment)
        prefix += increment
        reset = yield index, start, evidence
        if evidence >= limit or reset:
            minima.clear()


def regular_vote_ends(scored_attacks: Sequence[int], attacks: Sequence[int], max_gap_ratio: float) -> set[int]:
    """Use observed attacks within each vote window, including attacks with no score."""
    eligible = set()
    for index in range(VOTE_WINDOW - 1, len(scored_attacks)):
        first = bisect_left(attacks, scored_attacks[index - VOTE_WINDOW + 1])
        last = bisect_right(attacks, scored_attacks[index])
        observed = attacks[first:last]
        gaps = [right - left for left, right in zip(observed, observed[1:]) if right > left]
        if not gaps or max(gaps) <= max_gap_ratio * median(gaps):
            eligible.add(index)
    return eligible


def _new_rotation_counts(anchors: Sequence[int | None]) -> Iterator[int]:
    previous = None
    for anchor in anchors:
        if anchor is None or (previous is not None and anchor < previous):
            raise ValueError("coverage evaluation requires ordered rotation anchors")
        yield ROTATIONS_PER_WINDOW if previous is None else min(ROTATIONS_PER_WINDOW, anchor - previous)
        previous = anchor


def covered_alert_times(
    labels: Sequence[VerdictLabel],
    times: Sequence[int],
    anchors: Sequence[int | None],
    minimum_coverage: int,
    *,
    attack_times: Sequence[int] = (),
    max_vote_age_ns: int = 0,
    eligible_vote_ends: set[int] | None = None,
    reset_after_alert: bool = True,
) -> list[int]:
    """Apply the vote count and a rolling share of newly covered rotations."""
    if minimum_coverage <= 0:
        raise ValueError("minimum rotation coverage must be positive")
    votes: deque[tuple[int, bool]] = deque(maxlen=VOTE_WINDOW)
    coverage: deque[tuple[int, bool, int]] = deque()
    covered = positive = 0
    alerts = []

    for index, (label, at, added) in enumerate(zip(labels, times, _new_rotation_counts(anchors), strict=True)):
        if not added:
            continue
        suspicious = label is VerdictLabel.CHEAT_LIKE
        attack = attack_times[index] if max_vote_age_ns else 0
        votes.append((attack, suspicious))
        coverage.append((added, suspicious, attack))
        covered += added
        positive += added * suspicious

        if max_vote_age_ns:
            while attack - votes[0][0] > max_vote_age_ns:
                votes.popleft()
            while attack - coverage[0][2] > max_vote_age_ns:
                old_count, old_suspicious, _ = coverage.popleft()
                covered -= old_count
                positive -= old_count * old_suspicious

        while covered > minimum_coverage:
            old_count, old_suspicious, old_attack = coverage.popleft()
            removed = min(old_count, covered - minimum_coverage)
            covered -= removed
            positive -= removed * old_suspicious
            if removed < old_count:
                coverage.appendleft((old_count - removed, old_suspicious, old_attack))

        # A small number of widely spaced votes can fill the coverage window by themselves.
        if ((eligible_vote_ends is None or index in eligible_vote_ends)
                and len(votes) == VOTE_WINDOW and sum(suspicious for _, suspicious in votes) >= CHEAT_VOTES
                and covered == minimum_coverage and positive * VOTE_WINDOW >= covered * CHEAT_VOTES):
            alerts.append(at)
            if reset_after_alert:
                votes.clear()
                coverage.clear()
                covered = positive = 0
                # Rotation counts continue across alerts, so previous windows do not regain weight.

    return alerts


def first_alert_boundary(scores: Sequence[float], anchors: Sequence[int | None] = (),
                         minimum_coverage: int = 0, *, attack_times: Sequence[int] = (),
                         max_vote_age_ns: int = 0, eligible_vote_ends: set[int] | None = None) -> float | None:
    """Find the largest score threshold at which the supplied prefix could issue any alert."""
    limits = alert_score_limits(scores, anchors, minimum_coverage,
                                attack_times=attack_times, max_vote_age_ns=max_vote_age_ns,
                                eligible_vote_ends=eligible_vote_ends)
    return max((limit for _, limit in limits), default=None)


def alert_score_limits(scores: Sequence[float], anchors: Sequence[int | None] = (),
                       minimum_coverage: int = 0, *, attack_times: Sequence[int] = (),
                       max_vote_age_ns: int = 0, eligible_vote_ends: set[int] | None = None) -> Iterator[tuple[int, float]]:
    """Yield score limits at positions that can trigger a first alert before any reset."""
    if not minimum_coverage:
        for index in range(VOTE_WINDOW - 1, len(scores)):
            if ((eligible_vote_ends is None or index in eligible_vote_ends)
                    and fits_vote_age(attack_times, index, max_vote_age_ns)):
                yield index, sorted(scores[index - VOTE_WINDOW + 1:index + 1])[-CHEAT_VOTES]
        return
    if minimum_coverage < 0:
        raise ValueError("minimum rotation coverage must be positive")

    votes: deque[float] = deque(maxlen=VOTE_WINDOW)
    coverage: deque[tuple[int, float]] = deque()
    covered = 0
    required_positive = (minimum_coverage * CHEAT_VOTES + VOTE_WINDOW - 1) // VOTE_WINDOW
    for index, (score, added) in enumerate(zip(scores, _new_rotation_counts(anchors), strict=True)):
        if not added:
            continue
        votes.append(score)
        coverage.append((added, score))
        covered += added
        while covered > minimum_coverage:
            old_count, old_score = coverage.popleft()
            removed = min(old_count, covered - minimum_coverage)
            covered -= removed
            if removed < old_count:
                coverage.appendleft((old_count - removed, old_score))

        if len(votes) == VOTE_WINDOW and covered == minimum_coverage:
            # Before the first alert, no observation has reset the vote or coverage window.
            vote_limit = sorted(votes)[-CHEAT_VOTES]
            remaining = required_positive
            for count, covered_score in sorted(coverage, key=lambda item: item[1], reverse=True):
                remaining -= count
                if remaining <= 0:
                    yield index, min(vote_limit, covered_score)
                    break
