import hashlib
import logging

from redis import Redis
from redis.exceptions import RedisError

logger = logging.getLogger("auth.throttle")

# Connect and read timeouts: a dead or silent Valkey must not hang a login.
VALKEY_TIMEOUT_SECONDS = 0.5


class Throttled(Exception):
    def __init__(self, retry_after: int):
        super().__init__("throttled")
        self.retry_after = retry_after


def make_valkey(url: str) -> Redis:
    return Redis.from_url(
        url,
        socket_connect_timeout=VALKEY_TIMEOUT_SECONDS,
        socket_timeout=VALKEY_TIMEOUT_SECONDS,
    )


class LoginThrottle:
    """Counts failed logins per (email, client ip). Valkey errors fail open."""

    def __init__(self, client: Redis | None, limit: int = 5, window_seconds: int = 900):
        self._client = client
        self._limit = limit
        self._window = window_seconds

    @staticmethod
    def key(email: str, ip: str) -> str:
        digest = hashlib.sha256(email.lower().encode("utf-8", "surrogatepass")).hexdigest()
        return f"auth:fail:{digest}:{ip}"

    def reserve(self, email: str, ip: str) -> bool:
        """Reserve one attempt before any password work. Every attempt counts, failed or not.

        Raises Throttled when this attempt is over the limit. Returns True when a slot was
        reserved (so a success may clear it) and False when Valkey is unavailable (fail open).
        INCR and EXPIRE NX run in one MULTI, so the key never exists without a TTL.
        """
        if self._client is None:
            return False
        key = self.key(email, ip)
        try:
            pipe = self._client.pipeline()  # transactional: MULTI/EXEC
            pipe.incr(key)
            pipe.expire(key, self._window, nx=True)  # the window starts at the first attempt
            pipe.ttl(key)
            count, _, ttl = pipe.execute()
        except RedisError as exc:
            _warn_unavailable(exc)
            return False
        if count > self._limit:
            raise Throttled(retry_after=ttl if ttl > 0 else self._window)
        return True

    def clear(self, email: str, ip: str) -> None:
        if self._client is None:
            return
        try:
            self._client.delete(self.key(email, ip))
        except RedisError as exc:
            _warn_unavailable(exc)


def _warn_unavailable(exc: Exception) -> None:
    # Only the exception class: messages and URLs can carry the password.
    logger.warning("login throttle unavailable, failing open: %s", type(exc).__name__)
