"""Discrete-event replay of the plugin's inference batching and request deadlines."""

from bisect import bisect_right
from collections import deque
from dataclasses import dataclass
from heapq import heappop, heappush, nsmallest
from math import ceil, isfinite
from typing import Sequence

from app.quota import DEFAULT_QUOTA_WINDOW_SECONDS, QuotaDenial, QuotaLimiter

MILLISECOND = 1_000_000
SECOND = 1000 * MILLISECOND
MAX_IN_FLIGHT = 2
DEFAULT_BATCH_WAIT_NS = 100 * MILLISECOND


@dataclass(frozen=True)
class TransportProfile:
    response_ns: int
    timeout_ns: int = 2000 * MILLISECOND
    batch_size: int = 8
    maximum_batch_size: int | None = None
    batch_wait_ns: int = DEFAULT_BATCH_WAIT_NS
    quota_samples: int = 0
    quota_window_seconds: float = DEFAULT_QUOTA_WINDOW_SECONDS

    def __post_init__(self) -> None:
        if self.response_ns < 0 or self.timeout_ns <= 0 or self.batch_size < 1:
            raise ValueError("replay transport requires a nonnegative response time and positive timeout and batch size")
        if self.maximum_batch_size is not None and self.maximum_batch_size < 1:
            raise ValueError("replay transport maximum batch size must be positive")
        if self.batch_wait_ns < 0:
            raise ValueError("replay transport batch wait must be nonnegative")
        if self.quota_samples < 0 or not isfinite(self.quota_window_seconds) or self.quota_window_seconds <= 0:
            raise ValueError("replay transport requires a nonnegative quota and a finite positive quota window")

    @property
    def batch_limit(self) -> int:
        return max(self.batch_size, self.maximum_batch_size or self.batch_size)


@dataclass(frozen=True)
class Delivery:
    arrival_times: tuple[int | None, ...]
    dispatched_batches: int
    queue_rejections: int
    expired_in_queue: int
    expired_in_flight: int
    server_accepted_windows: int = 0
    http_429_responses: int = 0
    quota_rejected_windows: int = 0
    quota_pause_rejections: int = 0
    quota_queue_replacements: int = 0
    estimated_deadline_skips: int = 0


@dataclass(frozen=True)
class _Pending:
    index: int
    player: str
    ready_at: int
    deadline_at: int


@dataclass(frozen=True)
class _Request:
    samples: list[_Pending]
    denial: QuotaDenial | None
    quota_limited: bool


def simulate_delivery(submissions: Sequence[tuple[str, int]], profile: TransportProfile, *,
                      original_ready_times: Sequence[int] | None = None, coordinate_quota: bool = False,
                      response_estimate_ns: int | None = None) -> Delivery:
    """Replay one gateway with optional coordination and a response estimate for dispatch deadlines."""
    if response_estimate_ns is not None and response_estimate_ns < 0:
        raise ValueError("response estimate must be nonnegative")
    source_times = (stamp for _, stamp in submissions) if original_ready_times is None else original_ready_times
    rows = []
    for index, ((player, at), source_at) in enumerate(zip(submissions, source_times, strict=True)):
        if source_at > at:
            raise ValueError("a window cannot be submitted before it is ready")
        rows.append(_Pending(index, player, at, source_at + profile.timeout_ns))
    rows.sort(key=lambda item: item.ready_at)
    delivered: list[int | None] = [None] * len(rows)
    if not rows:
        return Delivery((), 0, 0, 0, 0)

    pending: dict[str, deque[_Pending]] = {}
    in_flight: list[tuple[int, int, _Request]] = []
    busy_players: set[str] = set()
    flush_delay = min(profile.batch_wait_ns, profile.timeout_ns // 2)
    gather_delay = min(MILLISECOND, flush_delay)
    response_delay = min(profile.response_ns, profile.timeout_ns)
    can_receive_response = profile.response_ns < profile.timeout_ns
    quota = QuotaLimiter(profile.quota_samples, profile.quota_window_seconds) if profile.quota_samples else None
    coordinated_quota = quota if coordinate_quota else None
    quota_resume_at = None
    next_quota_batch_limit = 0
    quota_probe_in_flight = False
    last_quota_player = None
    waited = next_input = total_batches = rejected = expired_queue = expired_flight = 0
    server_accepted_windows = http_429_responses = quota_rejected_windows = quota_pause_rejections = 0
    quota_queue_replacements = 0
    estimated_deadline_skips = 0
    now = start_at = rows[0].ready_at

    while next_input < len(rows) or pending or in_flight:
        freed_worker = False
        while in_flight and in_flight[0][0] == now:
            _, _, request = heappop(in_flight)
            batch = request.samples
            freed_worker = True
            busy_players.difference_update(item.player for item in batch)
            if request.quota_limited:
                quota_probe_in_flight = False
            if not can_receive_response:
                expired_flight += len(batch)
            elif request.denial is not None:
                http_429_responses += 1
                quota_rejected_windows += len(batch)
                resume_at = now + request.denial.retry_after_seconds * SECOND
                if quota_resume_at is None or resume_at >= quota_resume_at:
                    quota_resume_at = resume_at
                    next_quota_batch_limit = request.denial.next_batch_limit
            else:
                if request.quota_limited:
                    last_quota_player = batch[-1].player
                for item in batch:
                    if now < item.deadline_at:
                        delivered[item.index] = now
                    else:
                        expired_flight += 1

        for player, queue in list(pending.items()):
            count = len(queue)
            if original_ready_times is not None:
                queue = deque(item for item in queue if now < item.deadline_at)
            else:
                while queue and now >= queue[0].deadline_at:
                    queue.popleft()
            expired = count - len(queue)
            waited -= expired
            expired_queue += expired
            if response_estimate_ns is not None:
                count = len(queue)
                queue = deque(item for item in queue if now + response_estimate_ns < item.deadline_at)
                skipped = count - len(queue)
                waited -= skipped
                estimated_deadline_skips += skipped
            if not queue:
                del pending[player]
            else:
                pending[player] = queue

        quota_wait = max(0, quota_resume_at - now) if quota_resume_at is not None else 0
        while next_input < len(rows) and rows[next_input].ready_at == now:
            item = rows[next_input]
            next_input += 1
            remaining = item.deadline_at - now
            if remaining <= 0:
                expired_queue += 1
                continue
            if response_estimate_ns is not None and remaining <= response_estimate_ns:
                estimated_deadline_skips += 1
                continue
            queue = pending.get(item.player)
            player_queue_full = queue is not None and len(queue) >= 2 * profile.batch_size
            if player_queue_full and 0 < quota_wait < remaining:
                queue.popleft()
                waited -= 1
                quota_queue_replacements += 1
            elif waited >= 128 * profile.batch_size or player_queue_full:
                rejected += 1
                continue
            if quota_wait >= remaining:
                quota_pause_rejections += 1
                continue
            pending.setdefault(item.player, deque()).append(item)
            waited += 1

        next_flush = next_quota_release = None
        while pending and not quota_wait and not quota_probe_in_flight and len(in_flight) < MAX_IN_FLIGHT:
            ready_players = [player for player in pending if player not in busy_players]
            if not ready_players:
                break
            quota_limited = next_quota_batch_limit > 0
            batch_limit = min(profile.batch_limit, next_quota_batch_limit) if quota_limited else profile.batch_limit
            if coordinated_quota is not None:
                capacity, release = coordinated_quota.available_capacity("replay", (now - start_at) / SECOND)
                if release is not None:
                    next_quota_release = max(now + 1, start_at + ceil(release * SECOND))
                    break
                if capacity is not None:
                    batch_limit = min(batch_limit, capacity)
            target = min(profile.batch_size, batch_limit)
            available = sum(len(pending[player]) for player in ready_players)
            oldest = min(pending[player][0].ready_at for player in ready_players)
            flush_at = oldest + flush_delay
            if response_estimate_ns is not None:
                first_deadline = min(item.deadline_at for player in ready_players for item in pending[player])
                flush_at = min(flush_at, first_deadline - response_estimate_ns - 1)
            if available < target and now < flush_at:
                next_flush = flush_at
                break
            if (not freed_worker and now != quota_resume_at and available >= target
                    and (quota_limited or available < batch_limit)):
                reached_threshold = nsmallest(
                    target,
                    (item.ready_at for player in ready_players for item in pending[player]),
                )[-1]
                gather_until = min(flush_at, reached_threshold + gather_delay)
                if now < gather_until:
                    next_flush = gather_until
                    break

            if quota_limited or coordinated_quota is not None:
                ready_players.sort()
                if last_quota_player is not None:
                    first = bisect_right(ready_players, last_quota_player)
                    ready_players = ready_players[first:] + ready_players[:first]
            if quota_limited:
                quota_probe_in_flight = True
                next_quota_batch_limit = 0
            player_order = deque(ready_players)
            batch = []
            while player_order and len(batch) < batch_limit:
                player = player_order.popleft()
                queue = pending.pop(player)
                batch.append(queue.popleft())
                if queue:
                    pending[player] = queue
                    player_order.append(player)
            waited -= len(batch)
            busy_players.update(item.player for item in batch)
            total_batches += 1
            # The server charges at dispatch in this fixed-RTT model, even if the reply times out.
            denial = quota.consume("replay", len(batch), now=(now - start_at) / SECOND) if quota else None
            if denial is None:
                server_accepted_windows += len(batch)
                if coordinated_quota is not None:
                    last_quota_player = batch[-1].player
            heappush(in_flight, (now + response_delay, total_batches, _Request(batch, denial, quota_limited)))

        events = []
        if next_input < len(rows):
            events.append(rows[next_input].ready_at)
        if in_flight:
            events.append(in_flight[0][0])
        if pending:
            if original_ready_times is not None:
                events.append(min(item.deadline_at for queue in pending.values() for item in queue))
            else:
                events.append(min(queue[0].deadline_at for queue in pending.values()))
            if quota_wait:
                events.append(now + quota_wait)
        if next_flush is not None:
            events.append(next_flush)
        if next_quota_release is not None:
            events.append(next_quota_release)
        if events:
            now = min(events)

    return Delivery(
        arrival_times=tuple(delivered), dispatched_batches=total_batches, queue_rejections=rejected,
        expired_in_queue=expired_queue, expired_in_flight=expired_flight,
        server_accepted_windows=server_accepted_windows, http_429_responses=http_429_responses,
        quota_rejected_windows=quota_rejected_windows, quota_pause_rejections=quota_pause_rejections,
        quota_queue_replacements=quota_queue_replacements,
        estimated_deadline_skips=estimated_deadline_skips,
    )
