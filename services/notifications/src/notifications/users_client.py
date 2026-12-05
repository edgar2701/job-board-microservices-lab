import asyncio
import logging
import random
import re
import time
from collections.abc import Awaitable, Callable, Iterable
from typing import Any

import httpx

from notifications.resilience import CircuitBreaker, retry_async

logger = logging.getLogger("notifications.users")
CACHE_PREFIX = "notifications:user-name:"
CACHE_TTL_SECONDS = 300
CACHE_TIMEOUT_SECONDS = 0.2
UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
RETRYABLE_STATUS_429 = 429


class _Retryable(Exception):
    """A failure worth another attempt: a timeout, a connection error, a 5xx or a 429."""


class _Refused(Exception):
    """Not sent at all (breaker open or no budget left): never retried."""


class UsersClient:
    """Display names from Users for the read path. Every call returns a value: an unknown name is None.
    The reader's token is forwarded to Users and never logged; a None is never cached."""

    def __init__(
        self,
        base_url: str,
        http: httpx.AsyncClient,
        cache: Any,
        breaker: CircuitBreaker,
        semaphore: asyncio.Semaphore,
        *,
        clock: Callable[[], float] = time.monotonic,
        rng: Any = random.Random(),
        sleep: Callable[[float], Awaitable[None]] = asyncio.sleep,
        deadline_seconds: float = 1.5,
        attempt_timeout: float = 0.8,
        connect_timeout: float = 0.3,
        attempts: int = 3,
    ):
        self._base_url = base_url.rstrip("/")
        self._http = http
        self._cache = cache
        self._breaker = breaker
        self._semaphore = semaphore
        self._clock = clock
        self._rng = rng
        self._sleep = sleep
        self._deadline_seconds = deadline_seconds
        self._attempt_timeout = attempt_timeout
        self._connect_timeout = connect_timeout
        self._attempts = attempts

    async def display_names(
        self, ids: Iterable[str], token: str, deadline: float | None = None
    ) -> dict[str, str | None]:
        """`deadline` is this call's budget in seconds (None: the constructor default, 1.5 s on the REST routes)."""
        unique = list(dict.fromkeys(ids))
        budget = self._deadline_seconds if deadline is None else deadline
        deadline_at = self._clock() + budget
        values = await asyncio.gather(*(self._resolve(user_id, token, deadline_at) for user_id in unique))
        return dict(zip(unique, values))

    async def aclose(self) -> None:
        await self._http.aclose()

    async def _resolve(self, user_id: str, token: str, deadline: float) -> str | None:
        try:
            if not isinstance(user_id, str) or not UUID.fullmatch(user_id):
                return None
            key = CACHE_PREFIX + user_id
            cached = await self._cache_get(key, deadline)
            if cached is not None:
                return cached
            async with self._semaphore:
                name = await retry_async(
                    lambda: self._fetch(user_id, token, deadline),
                    attempts=self._attempts,
                    deadline=deadline,
                    is_retryable=lambda exc: isinstance(exc, _Retryable),
                    rng=self._rng,
                    sleep=self._sleep,
                    clock=self._clock,
                )
        except Exception:
            # _Retryable, _Refused, or anything unexpected: the fallback, and nothing is stored.
            return None
        if name is not None:
            await self._cache_set(key, name, deadline)
        return name

    async def _fetch(self, user_id: str, token: str, deadline: float) -> str | None:
        remaining = deadline - self._clock()
        if remaining <= 0 or not self._breaker.allow():
            raise _Refused()
        timeout = min(self._attempt_timeout, remaining)
        settled = False
        try:
            try:
                async with asyncio.timeout(timeout):
                    response = await self._http.get(
                        f"{self._base_url}/{user_id}",
                        headers={"Authorization": f"Bearer {token}"},
                        timeout=httpx.Timeout(timeout, connect=min(self._connect_timeout, timeout)),
                    )
            except (TimeoutError, httpx.TransportError):
                self._breaker.record_failure()
                settled = True
                raise _Retryable() from None
            status = response.status_code
            if status == RETRYABLE_STATUS_429 or status >= 500:
                self._breaker.record_failure()
                settled = True
                raise _Retryable()
            # 200, 401, 403, 404 and other answers are normal answers: they count as success.
            self._breaker.record_success()
            settled = True
            if status != 200:
                return None
            name = response.json().get("display_name")
            return name if isinstance(name, str) and name else None
        finally:
            if not settled:
                self._breaker.release_probe()

    async def _cache_get(self, key: str, deadline: float) -> str | None:
        budget = min(CACHE_TIMEOUT_SECONDS, max(0.0, deadline - self._clock()))
        try:
            async with asyncio.timeout(budget):
                raw = await self._cache.get(key)
        except Exception:
            return None  # fail open: Valkey down or slow means a miss
        if raw is None:
            return None
        return raw.decode("utf-8") if isinstance(raw, bytes) else str(raw)

    async def _cache_set(self, key: str, value: str, deadline: float) -> None:
        budget = min(CACHE_TIMEOUT_SECONDS, max(0.0, deadline - self._clock()))
        try:
            async with asyncio.timeout(budget):
                await self._cache.set(key, value, ex=CACHE_TTL_SECONDS)
        except Exception:
            return None  # fail open: the next call simply asks Users again
