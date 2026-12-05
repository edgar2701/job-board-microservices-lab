import logging
from collections.abc import Awaitable, Callable
from typing import Any

logger = logging.getLogger("notifications.resilience")


class CircuitBreaker:
    """closed -> open after failure_threshold failures; open -> half-open after reset_timeout;
    half-open admits exactly one probe; its success closes, its failure re-opens. Every state change
    logs one WARN line. Counting is up to the caller (per attempt, retryable failures only)."""

    def __init__(
        self,
        failure_threshold: int,
        reset_timeout: float,
        clock: Callable[[], float],
        name: str = "users",
    ):
        self.failure_threshold = failure_threshold
        self.reset_timeout = reset_timeout
        self._clock = clock
        self.name = name
        self._state = "closed"
        self._failures = 0
        self._opened_at = 0.0
        self._probe_out = False

    @property
    def state(self) -> str:
        self._refresh()
        return self._state

    def allow(self) -> bool:
        self._refresh()
        if self._state == "closed":
            return True
        if self._state == "open" or self._probe_out:
            return False
        self._probe_out = True
        return True

    def record_success(self) -> None:
        self._refresh()
        if self._state == "half-open":
            self._probe_out = False
            self._failures = 0
            self._set("closed")
        elif self._state == "closed":
            self._failures = 0

    def record_failure(self) -> None:
        self._refresh()
        if self._state == "half-open":
            self._probe_out = False
            self._open()
        elif self._state == "closed":
            self._failures += 1
            if self._failures >= self.failure_threshold:
                self._open()

    def release_probe(self) -> None:
        # A probe that was cancelled says nothing about Users: the next attempt may probe again.
        if self._state == "half-open":
            self._probe_out = False

    def _refresh(self) -> None:
        if self._state == "open" and self._clock() - self._opened_at >= self.reset_timeout:
            self._set("half-open")

    def _open(self) -> None:
        self._opened_at = self._clock()
        self._failures = 0
        self._set("open")

    def _set(self, new_state: str) -> None:
        if new_state == self._state:
            return
        old, self._state = self._state, new_state
        logger.warning("circuit breaker %s: %s -> %s", self.name, old, new_state)


async def retry_async(
    fn: Callable[[], Awaitable[Any]],
    *,
    attempts: int,
    deadline: float,
    is_retryable: Callable[[BaseException], bool],
    rng: Any,
    sleep: Callable[[float], Awaitable[None]],
    clock: Callable[[], float],
    base_delay: float = 0.05,
    max_delay: float = 0.4,
) -> Any:
    """Calls fn up to `attempts` times. Full jitter: the pause is uniform in [0, min(max_delay,
    base_delay * 2**n)]. No pause that would reach the deadline: the last error is raised instead."""
    failed = 0
    while True:
        try:
            return await fn()
        except Exception as exc:
            failed += 1
            if failed >= attempts or not is_retryable(exc):
                raise
            bound = min(max_delay, base_delay * 2 ** (failed - 1))
            delay = rng.uniform(0, bound)
            if clock() + delay >= deadline:
                raise
            await sleep(delay)
