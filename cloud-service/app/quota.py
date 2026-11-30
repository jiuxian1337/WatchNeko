"""Per-tenant quota, counted in samples rather than requests.

Counting samples rather than requests is the whole design decision here: the plugin batches, so request
count is a function of the batch size the caller chose, not of how much data they are actually pushing. A
tenant who lowers their batch size would otherwise get proportionally more throughput out of the same
quota, which is exactly backwards.

The window slides, so a tenant who goes quiet regains capacity continuously instead of waiting for a
calendar minute to tick over.
"""

from __future__ import annotations

import time
from collections import deque
from dataclasses import dataclass
from math import ceil
from threading import Lock
from typing import Callable


DEFAULT_QUOTA_WINDOW_SECONDS = 60.0


@dataclass(frozen=True)
class QuotaDenial:
    retry_after_seconds: int
    next_batch_limit: int


class QuotaLimiter:
    """A sliding one-minute window of accepted samples, per tenant."""

    def __init__(
        self,
        samples_per_minute: int,
        window_seconds: float = DEFAULT_QUOTA_WINDOW_SECONDS,
        limit_resolver: Callable[[str], int | None] | None = None,
    ) -> None:
        if samples_per_minute < 0:
            raise ValueError("samples_per_minute must not be negative")
        if window_seconds <= 0:
            raise ValueError("window_seconds must be positive")
        self._limit = samples_per_minute
        self._window = window_seconds
        self._limit_resolver = limit_resolver
        self._usage: dict[str, deque[tuple[float, int]]] = {}
        self._totals: dict[str, int] = {}
        self._lock = Lock()

    def limit_for(self, tenant_id: str) -> int | None:
        """This tenant's ceiling, or ``None`` when it has none.

        A quota of ``0`` means **unlimited**, at either level: a tenant configured with 0 is uncapped, and a
        default of 0 makes every tenant without its own quota uncapped. Zero is a meaningful setting rather
        than a missing one, which is why the resolver's ``None`` (no tenant row) stays distinct from its
        ``0`` (a tenant that asked for no limit).
        """
        if self._limit_resolver is not None:
            resolved = self._limit_resolver(tenant_id)
            if resolved is not None:
                return None if resolved <= 0 else resolved
        return None if self._limit <= 0 else self._limit

    @property
    def limit(self) -> int:
        """The default ceiling. ``0`` means unlimited."""
        return self._limit

    def used(self, tenant_id: str, now: float | None = None) -> int:
        """Samples this tenant has spent inside the current window."""
        with self._lock:
            self._evict(tenant_id, now if now is not None else time.monotonic())
            return self._totals.get(tenant_id, 0)

    def available_capacity(self, tenant_id: str, now: float) -> tuple[int | None, float | None]:
        """Current sample capacity and the next release time when capacity is exhausted."""
        with self._lock:
            self._evict(tenant_id, now)
            limit = self.limit_for(tenant_id)
            if limit is None:
                return None, None
            remaining = limit - self._totals.get(tenant_id, 0)
            if remaining > 0:
                return remaining, None
            expires_at, _ = self._first_release(tenant_id, remaining)
            return 0, expires_at

    def try_consume(self, tenant_id: str, count: int, now: float | None = None) -> bool:
        return self.consume(tenant_id, count, now) is None

    def consume(self, tenant_id: str, count: int, now: float | None = None) -> QuotaDenial | None:
        """Charge a complete batch, or give the time and capacity for a smaller submission."""
        if count < 0:
            raise ValueError("count must not be negative")

        with self._lock:
            stamp = now if now is not None else time.monotonic()
            self._evict(tenant_id, stamp)
            total = self._totals.get(tenant_id, 0)
            limit = self.limit_for(tenant_id)
            if limit is not None and total + count > limit:
                return self._next_capacity(tenant_id, limit - total, stamp)

            if count:
                self._usage.setdefault(tenant_id, deque()).append((stamp, count))
                self._totals[tenant_id] = total + count
            return None

    def _next_capacity(self, tenant_id: str, remaining: int, stamp: float) -> QuotaDenial:
        if remaining > 0:
            return QuotaDenial(0, remaining)
        expires_at, capacity = self._first_release(tenant_id, remaining)
        return QuotaDenial(max(1, ceil(expires_at - stamp)), capacity)

    def _first_release(self, tenant_id: str, remaining: int) -> tuple[float, int]:
        for accepted_at, count in self._usage[tenant_id]:
            remaining += count
            if remaining > 0:
                return accepted_at + self._window, remaining
        raise RuntimeError("finite quota has no expiring samples")

    def _evict(self, tenant_id: str, now: float) -> None:
        usage = self._usage.get(tenant_id)
        if not usage:
            return
        cutoff = now - self._window
        while usage and usage[0][0] <= cutoff:
            _, count = usage.popleft()
            self._totals[tenant_id] -= count
        if not usage:
            del self._usage[tenant_id]
            del self._totals[tenant_id]
