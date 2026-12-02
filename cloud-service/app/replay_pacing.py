"""Causal admission policies for budgeted inference replay."""

from bisect import bisect_left
from collections import deque
from itertools import accumulate
from typing import Sequence

from app.evidence import VOTE_WINDOW
from app.replay_transport import MILLISECOND, SECOND

INTERVAL_NS = 700 * MILLISECOND
PHASES_NS = tuple(range(0, INTERVAL_NS, 100 * MILLISECOND))
MAX_BUFFER_NS = SECOND
BURST_CREDITS = VOTE_WINDOW // 2
GATE_PERCENTILE = 0.75


def gate_threshold(normal_scores: Sequence[float], weights: Sequence[float]) -> float:
    ordered = sorted(zip(normal_scores, weights, strict=True), key=lambda row: row[0])
    cumulative = list(accumulate(weight for _, weight in ordered))
    return ordered[bisect_left(cumulative, cumulative[-1] * GATE_PERCENTILE)][0]


def paired_submissions(ready_times: Sequence[int], anchors: Sequence[int | None], *, wait_ns: int,
                       closest: bool, use_recent_pace: bool = False) -> list[tuple[int, int]]:
    """Keep an adjacent pair per triple, with the first and third as the timeout fallback."""
    if len(ready_times) != len(anchors) or wait_ns < 0:
        raise ValueError("pair selection requires matching readiness and anchors, and a nonnegative wait")
    selected = []
    for first in range(0, len(ready_times), 3):
        last = first + 2
        deadline = ready_times[first] + wait_ns
        if use_recent_pace and (first < 3 or ready_times[first - 1] - ready_times[first - 3] > wait_ns):
            selected.append((first, ready_times[first]))
            if last < len(ready_times):
                selected.append((last, ready_times[last]))
            continue
        if last >= len(ready_times):
            selected.append((first, deadline))
            break
        third_ready = ready_times[last]
        if third_ready > deadline:
            selected.extend(((first, deadline), (last, third_ready)))
            continue

        start = first + 1
        left, middle, right = anchors[first:last + 1]
        if closest and left is not None and middle is not None and right is not None:
            if middle - left <= right - middle:
                start = first
        selected.extend(((start, third_ready), (start + 1, third_ready)))
    return selected


def budgeted_submissions(ready_times: Sequence[int], phase_ns: int, mode: str,
                         local_flags: Sequence[bool] = ()) -> list[tuple[int, int]]:
    """Return ordered pairs of original window index and actual submission time."""
    if mode == "all":
        return list(enumerate(ready_times))
    if not ready_times:
        return []

    next_credit = ready_times[0] + phase_ns
    selected = []
    recent = deque(maxlen=VOTE_WINDOW)
    local_history = deque(maxlen=3)
    credits = 0
    for index, ready_at in enumerate(ready_times):
        if ready_at >= next_credit:
            next_credit = ready_at + INTERVAL_NS
            if mode == "spaced":
                selected.append((index, ready_at))
            else:
                credits = min(VOTE_WINDOW, credits + 1)
        if mode == "spaced":
            continue

        while recent and ready_at - ready_times[recent[0]] >= MAX_BUFFER_NS:
            recent.popleft()
        recent.append(index)
        minimum = BURST_CREDITS
        if mode == "prioritized":
            local_history.append((ready_at, local_flags[index]))
            if sum(flag and ready_at - at < MAX_BUFFER_NS for at, flag in local_history) < 2:
                minimum = VOTE_WINDOW
        if credits >= minimum and len(recent) >= 3:
            picked = list(recent)[-credits:]
            selected.extend((item, ready_at) for item in picked)
            recent.clear()
            credits -= len(picked)
    return selected
