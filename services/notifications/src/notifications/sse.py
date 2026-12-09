"""Live fan-out to SSE streams. One psubscribe per process on Valkey (`notifications:user:*`); each stream
has a bounded queue. The stream replays from DynamoDB when the client sends Last-Event-ID, then drains the
live queue, skipping ids already sent (a set, not a comparison: ids are time based and a late event can
carry a lower id).

Frames: `id: <notification id>`, `event: notification`, `data: <Notification JSON>`; heartbeat `: ping`."""

import asyncio
import json
import logging
import time
import weakref
from collections.abc import AsyncIterator, Callable
from contextlib import suppress
from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import Any

from notifications.auth import Claims
from notifications.inbox import TTL_DAYS, notification_json, parse_notification_id

logger = logging.getLogger("notifications.sse")
CHANNEL_PREFIX = "notifications:user:"
PATTERN = CHANNEL_PREFIX + "*"
MAX_STREAMS_PER_USER = 5
QUEUE_MAX = 100
REPLAY_MAX = 100
NAME_BUDGET_SECONDS = 1.5
WAIT_STEP_SECONDS = 0.5
HEARTBEAT = ": ping\n\n"


class TooManyStreams(Exception):
    pass


class ReplayUnavailable(Exception):
    """The Last-Event-ID cannot be replayed: it is older than the retention, or more than REPLAY_MAX items are pending."""


@dataclass(eq=False)
class Subscription:
    user_id: str
    queue: asyncio.Queue = field(default_factory=lambda: asyncio.Queue(maxsize=QUEUE_MAX))
    closed: asyncio.Event = field(default_factory=asyncio.Event)
    wake: asyncio.Event = field(default_factory=asyncio.Event)

    def close(self) -> None:
        self.closed.set()
        self.wake.set()


class Hub:
    """The process-wide live feed. `dispatch` is the seam used by the listener and by the tests."""

    def __init__(self, redis: Any, *, backoff_start: float = 0.5, backoff_cap: float = 10.0):
        self._redis = redis
        self._subs: dict[str, set[Subscription]] = {}
        self._task: asyncio.Task | None = None
        self._backoff_start = backoff_start
        self._backoff_cap = backoff_cap
        self._stopping = False
        self.connected = False  # True while the psubscribe is confirmed

    def subscribe(self, user_id: str) -> Subscription:
        current = self._subs.setdefault(user_id, set())
        if len(current) >= MAX_STREAMS_PER_USER:
            raise TooManyStreams()
        sub = Subscription(user_id)
        current.add(sub)
        return sub

    def unsubscribe(self, sub: Subscription) -> None:
        current = self._subs.get(sub.user_id)
        if current is None:
            return
        current.discard(sub)
        if not current:
            del self._subs[sub.user_id]

    def streams(self, user_id: str) -> int:
        return len(self._subs.get(user_id, ()))

    def dispatch(self, user_id: str, payload: dict[str, Any]) -> None:
        for sub in list(self._subs.get(user_id, ())):
            if sub.closed.is_set():
                continue
            try:
                sub.queue.put_nowait(payload)
            except asyncio.QueueFull:
                # A full queue cannot take a close sentinel: close the subscription instead. The client
                # reconnects with Last-Event-ID and the replay supplies what it missed.
                sub.close()
                continue
            sub.wake.set()

    def _close_all(self) -> None:
        for subs in self._subs.values():
            for sub in subs:
                sub.close()

    async def start(self) -> None:
        self._stopping = False
        self._task = asyncio.create_task(self._listen(), name="sse-hub")

    async def stop(self) -> None:
        self._stopping = True
        task, self._task = self._task, None
        if task is not None:
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task
        self._close_all()

    async def _listen(self) -> None:
        backoff = self._backoff_start
        while not self._stopping:
            pubsub = self._redis.pubsub()
            try:
                await pubsub.psubscribe(PATTERN)
                # Every (re)connection: a subscription made before this point may have missed messages.
                self._close_all()
                self.connected = True
                backoff = self._backoff_start
                while not self._stopping:
                    message = await pubsub.get_message(ignore_subscribe_messages=True, timeout=1.0)
                    if message is not None and message.get("type") == "pmessage":
                        self._fan_out(message)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                self.connected = False
                logger.warning("live listener lost its Valkey connection, reconnecting: %s", type(exc).__name__)
                await asyncio.sleep(backoff)
                backoff = min(backoff * 2, self._backoff_cap)
            finally:
                with suppress(Exception):
                    await pubsub.aclose()

    def _fan_out(self, message: dict[str, Any]) -> None:
        # Valkey returns channel and data as bytes (no decode_responses on this client).
        try:
            channel = message["channel"].decode("utf-8")
            body = json.loads(message["data"])
        except (KeyError, AttributeError, ValueError, UnicodeDecodeError):
            logger.warning("dropped a malformed live message")
            return
        if channel.startswith(CHANNEL_PREFIX) and isinstance(body, dict):
            self.dispatch(channel[len(CHANNEL_PREFIX):], body)


def _frame(view: dict[str, Any]) -> str:
    if view.get("kind") == "state":
        # State signals carry no id: an id-less `event: state` frame, never tracked for replay.
        return f"event: state\ndata: {json.dumps(view, separators=(',', ':'))}\n\n"
    return f"id: {view['id']}\nevent: notification\ndata: {json.dumps(view, separators=(',', ':'))}\n\n"


async def _fill_names(views: list[dict[str, Any]], users_client: Any, token: str) -> None:
    names = await users_client.display_names(
        [view["actor_id"] for view in views], token, deadline=NAME_BUDGET_SECONDS
    )
    for view in views:
        view["actor_name"] = names.get(view["actor_id"])


def _notification_epoch(last_event_id: str) -> float:
    """The time in the notification id, as seconds (UTC)."""
    stamp, _ = parse_notification_id(last_event_id)
    moment = datetime.strptime(stamp[:15], "%Y%m%dT%H%M%S").replace(
        tzinfo=UTC, microsecond=int(stamp[15:18]) * 1000
    )
    return moment.timestamp()


async def fetch_replay(
    inbox: Any,
    users_client: Any,
    claims: Claims,
    last_event_id: str | None,
    clock: Callable[[], float] = time.time,
) -> list[dict[str, Any]]:
    """The replay payloads for Last-Event-ID. The route awaits this before the response starts, so a
    DynamoDB outage can still answer 503. Empty without Last-Event-ID, and for a token already past exp
    (auth accepts 30 s of leeway at connect; such a stream connects and sends nothing). Raises
    ReplayUnavailable when the id is past the retention or more than REPLAY_MAX items are pending."""
    if last_event_id is None or clock() >= claims.exp:
        return []
    if _notification_epoch(last_event_id) < clock() - TTL_DAYS * 86400:
        raise ReplayUnavailable("retention")
    items = await asyncio.to_thread(inbox.query_after, str(claims.user_id), last_event_id, REPLAY_MAX)
    if len(items) > REPLAY_MAX:
        raise ReplayUnavailable("over limit")
    views = [notification_json(item) for item in items]
    await _fill_names(views, users_client, claims.token)
    return views


async def event_stream(
    hub: Hub,
    sub: Subscription,
    users_client: Any,
    claims: Claims,
    replay: list[dict[str, Any]],
    heartbeat_interval: float,
    stop_event: Any,
    clock: Callable[[], float] = time.time,
) -> AsyncIterator[str]:
    """The frames of one stream: the prepared replay, then the live queue. The caller subscribed already (so
    the slot check ran first). The stream ends at exp exactly (no leeway): every frame is checked against exp
    right before it is yielded, because the names may have come back after exp. The finally releases the
    subscription when the stream ends, is cancelled by a disconnect, or raises."""
    seen: set[str] = set()

    def done() -> bool:
        return stop_event.is_set() or clock() >= claims.exp

    try:
        for view in replay:
            if done():
                return
            seen.add(view["id"])
            yield _frame(view)
        loop = asyncio.get_running_loop()
        last_beat = loop.time()
        while True:
            if done():
                return
            if not sub.queue.empty():
                payload = sub.queue.get_nowait()
                if payload.get("kind") == "state":
                    # State signals carry no id: they emit an id-less frame and never advance
                    # Last-Event-ID, so they are not tracked for replay or deduplication.
                    if done():
                        return
                    yield _frame(dict(payload))
                    last_beat = loop.time()
                    continue
                if payload["id"] in seen:
                    continue
                seen.add(payload["id"])
                view = dict(payload)
                await _fill_names([view], users_client, claims.token)
                if done():
                    return
                yield _frame(view)
                last_beat = loop.time()
                continue
            if sub.closed.is_set():
                return
            now = loop.time()
            if now - last_beat >= heartbeat_interval:
                yield HEARTBEAT
                last_beat = loop.time()
                continue
            # No await between the emptiness check and the clear: a dispatch cannot slip in between.
            sub.wake.clear()
            timeout = min(
                last_beat + heartbeat_interval - now,
                WAIT_STEP_SECONDS,
                max(claims.exp - clock(), 0.0),
            )
            with suppress(TimeoutError):
                await asyncio.wait_for(sub.wake.wait(), timeout)
    finally:
        hub.unsubscribe(sub)


def open_stream(
    hub: Hub,
    sub: Subscription,
    users_client: Any,
    claims: Claims,
    replay: list[dict[str, Any]],
    heartbeat_interval: float,
    stop_event: Any,
    clock: Callable[[], float] = time.time,
) -> AsyncIterator[str]:
    """event_stream plus a finalizer: a generator dropped before its first frame never runs its finally,
    so the slot is also released when the response lets go of the generator (unsubscribe is idempotent)."""
    body = event_stream(hub, sub, users_client, claims, replay, heartbeat_interval, stop_event, clock)
    weakref.finalize(body, hub.unsubscribe, sub)
    return body
