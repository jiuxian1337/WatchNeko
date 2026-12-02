"""Metrics, in the Prometheus text exposition format.

Written by hand rather than pulled from a client library: the surface is five counters and a gauge, the
format is a dozen lines of text, and a dependency that exists only to print numbers is a dependency that
has to be kept alive.

The five families here are not decoration. Each one is a number an operator needs in order to answer a
specific question, and together they are what the rollback decision reads:

* **samples per tenant** — is the quota sane, and is a server sending far more than it should?
* **verdict distribution** — has the model started calling everything cheat, or everything legit?
* **model version** — which model is answering right now?
* **error rate** — is the service healthy at all?
* **queue backlog** — is work piling up faster than it drains?
"""

from __future__ import annotations

from collections import Counter, deque
from dataclasses import dataclass, field
from threading import RLock
from typing import Iterable

LABELS = ("cheat_like", "legit_like", "uncertain")


@dataclass
class Metrics:
    """Counters the service keeps as it serves."""

    samples_by_tenant: Counter[str] = field(default_factory=Counter)
    verdicts: Counter[str] = field(default_factory=Counter)
    requests: int = 0
    errors: int = 0
    queue_backlog: int = 0
    model_id: str = "none"
    dataset_id: str = "none"
    rollbacks: int = 0
    other_errors: int = 0
    training_errors: int = 0
    _lock: RLock = field(default_factory=RLock, init=False, repr=False)
    _statuses: Counter[str] = field(default_factory=Counter, init=False)
    _deployments: dict = field(default_factory=dict, init=False)

    def record_samples(self, tenant_id: str, count: int) -> None:
        with self._lock:
            self.samples_by_tenant[tenant_id] += count

    def record_verdicts(self, labels: list[str]) -> None:
        with self._lock:
            self.verdicts.update(labels)

    def record_request(self) -> None:
        with self._lock:
            self.requests += 1

    def record_error(self) -> None:
        with self._lock:
            self.errors += 1

    def record_other_error(self) -> None:
        with self._lock:
            self.other_errors += 1

    def record_training_error(self) -> None:
        with self._lock:
            self.training_errors += 1

    def record_status(self, status: str) -> None:
        with self._lock:
            self._statuses[status] += 1

    def record_deployment(
        self, tenant_id: str, version: int, generation: int, shadow: bool, *,
        labels: Iterable[str] = (), failure: bool = False,
    ) -> None:
        key = (tenant_id, version, shadow)
        with self._lock:
            current = self._deployments.get(key)
            if current is None or generation > current[0]:
                current = (generation, deque(maxlen=100))
                self._deployments[key] = current
            if generation == current[0]:
                current[1].append((failure, Counter(labels)))

    def deployment_health(self, tenant_id: str, version: int, generation: int) -> tuple[int, int, Counter]:
        with self._lock:
            state = self._deployments.get((tenant_id, version, False))
            if state is None or state[0] != generation:
                return 0, 0, Counter()
            return _summarize(state[1])

    def record_publish(self, model_id: str, dataset_id: str) -> None:
        with self._lock:
            self.model_id = model_id
            self.dataset_id = dataset_id

    def record_rollback(self) -> None:
        with self._lock:
            self.rollbacks += 1

    @property
    def error_rate(self) -> float:
        return 0.0 if self.requests == 0 else self.errors / self.requests

    @property
    def total_verdicts(self) -> int:
        return sum(self.verdicts.values())

    def cheat_ratio(self) -> float:
        """Share of verdicts that came back cheat-like. The signal a runaway model shows up in first."""
        total = self.total_verdicts
        return 0.0 if total == 0 else self.verdicts.get("cheat_like", 0) / total

    def snapshot(self) -> dict:
        """The same numbers as :meth:`render`, as data — what the console's dashboard reads."""
        with self._lock:
            return self._snapshot()

    def _snapshot(self) -> dict:
        deployments = []
        for (tenant, version, shadow), (generation, records) in sorted(self._deployments.items()):
            requests, errors, verdicts = _summarize(records)
            deployments.append(dict(tenant=tenant, feature_version=version, shadow=shadow,
                                    generation=generation, requests=requests, errors=errors,
                                    verdicts={label: verdicts[label] for label in LABELS}))
        return {
            "samples_by_tenant": dict(sorted(self.samples_by_tenant.items())),
            "verdicts": {label: self.verdicts.get(label, 0) for label in LABELS},
            "requests": self.requests,
            "errors": self.errors,
            "error_rate": round(self.error_rate, 6),
            "queue_backlog": self.queue_backlog,
            "model_id": self.model_id,
            "dataset_id": self.dataset_id,
            "rollbacks": self.rollbacks,
            "cheat_ratio": round(self.cheat_ratio(), 6),
            "other_errors": self.other_errors,
            "training_errors": self.training_errors,
            "inference_statuses": dict(self._statuses),
            "deployments": deployments,
        }

    def render(self, active_models: list[dict[str, str]] | None = None) -> str:
        """The whole surface as Prometheus text."""
        with self._lock:
            return self._render(active_models)

    def _render(self, active_models: list[dict[str, str]] | None) -> str:
        lines: list[str] = []

        lines += _family(
            "watchneko_samples_total",
            "counter",
            "Feature samples accepted from a tenant.",
            [
                ({"tenant": tenant}, value)
                for tenant, value in sorted(self.samples_by_tenant.items())
            ],
        )
        lines += _family(
            "watchneko_verdicts_total",
            "counter",
            "Verdicts issued, by conclusion.",
            [( {"verdict": label}, self.verdicts.get(label, 0)) for label in LABELS],
        )
        lines += _family(
            "watchneko_requests_total", "counter", "Inference requests served.", [({}, self.requests)]
        )
        lines += _family(
            "watchneko_errors_total", "counter", "Requests that ended in an error.", [({}, self.errors)]
        )
        lines += _family(
            "watchneko_error_rate",
            "gauge",
            "Share of requests that ended in an error.",
            [({}, round(self.error_rate, 6))],
        )
        lines += _family(
            "watchneko_queue_backlog",
            "gauge",
            "Units of work waiting to be drained.",
            [({}, self.queue_backlog)],
        )
        lines += _family(
            "watchneko_rollbacks_total", "counter", "Model rollbacks performed.", [({}, self.rollbacks)]
        )
        lines += _family(
            "watchneko_model_info",
            "gauge",
            "The model currently answering, and the dataset behind it.",
            [({"model_id": self.model_id, "dataset_id": self.dataset_id}, 1)] if active_models is None
            else [(labels, 1) for labels in active_models],
        )
        lines += _family("watchneko_training_errors_total", "counter", "Training failures.",
                         [({}, self.training_errors)])
        lines += _family("watchneko_other_errors_total", "counter", "Failures outside inference.",
                         [({}, self.other_errors)])
        lines += _family("watchneko_inference_status_total", "counter", "Inference unavailable or refused.",
                         [({"status": key}, value) for key, value in sorted(self._statuses.items())])
        deployment_verdicts = []
        deployment_requests = []
        for (tenant, version, shadow), (generation, records) in sorted(self._deployments.items()):
            requests, errors, verdicts = _summarize(records)
            labels = {"tenant": tenant, "feature_version": str(version),
                      "mode": "shadow" if shadow else "active", "generation": str(generation)}
            deployment_requests += [({**labels, "result": "ok"}, requests - errors),
                                    ({**labels, "result": "error"}, errors)]
            deployment_verdicts += [({**labels, "verdict": label}, verdicts[label]) for label in LABELS]
        lines += _family("watchneko_deployment_requests", "gauge",
                         "Recent requests for each deployment.", deployment_requests)
        lines += _family("watchneko_deployment_verdicts", "gauge",
                         "Recent verdicts for each deployment.", deployment_verdicts)

        return "\n".join(lines) + "\n"


def _summarize(records) -> tuple[int, int, Counter]:
    errors = 0
    verdicts = Counter()
    for failure, labels in records:
        errors += int(failure)
        verdicts.update(labels)
    return len(records), errors, verdicts


def _family(
    name: str, kind: str, help_text: str, samples: list[tuple[dict[str, str], int | float]]
) -> list[str]:
    lines = [f"# HELP {name} {help_text}", f"# TYPE {name} {kind}"]
    for labels, value in samples:
        rendered = ",".join(f'{key}="{_escape(value)}"' for key, value in labels.items())
        selector = f"{{{rendered}}}" if rendered else ""
        lines.append(f"{name}{selector} {value}")
    return lines


def _escape(value: str) -> str:
    return str(value).replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n")
