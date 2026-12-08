import asyncio
import logging
import os
import re
import threading
import time
import uuid
from collections.abc import AsyncIterator, Callable
from concurrent.futures import Future, ThreadPoolExecutor
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from typing import Any, Protocol

import httpx
import redis.asyncio as aredis
from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi import Depends, FastAPI, Query, Request
from fastapi.responses import JSONResponse, StreamingResponse

from redis import Redis

from notifications import aws, auth, logs
from notifications.aws import AwsClients, QueueUrls
from notifications.config import Settings, load_settings
from notifications.inbox import (
    InboxStore,
    InvalidCursor,
    InvalidNotificationId,
    decode_cursor,
    encode_cursor,
    notification_json,
    parse_notification_id,
)
from notifications.consumer import ApplicationsConsumer, ValkeyPublisher, kafka_consumer, kafka_producer
from notifications.delivery import DeliveryWorker
from notifications.events import Failure, classify
from notifications.resilience import CircuitBreaker
from notifications.problems import install_problem_handlers, problem
from notifications.sse import (
    MAX_STREAMS_PER_USER,
    Hub,
    ReplayUnavailable,
    TooManyStreams,
    fetch_replay,
    open_stream,
)
from notifications.users_client import UsersClient

PING_TIMEOUT_SECONDS = 2.0
MAX_BODY_BYTES = 64 * 1024
REQUEST_ID_PATTERN = re.compile(r"[A-Za-z0-9._-]{1,128}")
logger = logging.getLogger("notifications.http")
STOP_TIMEOUT_SECONDS = 10.0
SSE_HEARTBEAT_SECONDS = 15.0


class Liveness(Protocol):
    def alive(self) -> bool: ...


class Background(Protocol):
    def start(self) -> None: ...

    def stop(self, timeout: float) -> bool: ...

    def alive(self) -> bool: ...


@dataclass
class Deps:
    key: rsa.RSAPublicKey
    settings: Settings
    ping: Callable[[], bool]
    aws: AwsClients | None = None
    queue_urls: QueueUrls | None = None
    inbox: InboxStore | None = None
    users_client: UsersClient | None = None
    consumer: Background | None = None
    worker: Background | None = None
    publisher: Any | None = None
    hub: Hub | None = None
    stop_event: threading.Event = field(default_factory=threading.Event)


def _request_id(scope: dict) -> str:
    for name, value in scope.get("headers", []):
        if name == b"x-request-id":
            candidate = value.decode("latin-1")
            if REQUEST_ID_PATTERN.fullmatch(candidate):
                return candidate
            break
    return uuid.uuid4().hex


def _declared_length(scope: dict) -> int | None:
    for name, value in scope.get("headers", []):
        if name == b"content-length":
            try:
                return int(value)
            except ValueError:
                return None
    return None


async def _buffer_body(scope: dict, receive: Callable[[], Any]) -> bytes | None:
    """The whole body, or None when it exceeds MAX_BODY_BYTES (declared or streamed)."""
    declared = _declared_length(scope)
    if declared is not None and declared > MAX_BODY_BYTES:
        return None
    chunks: list[bytes] = []
    total = 0
    while True:
        message = await receive()
        if message["type"] != "http.request":
            break
        chunk = message.get("body", b"")
        total += len(chunk)
        if total > MAX_BODY_BYTES:
            return None
        chunks.append(chunk)
        if not message.get("more_body", False):
            break
    return b"".join(chunks)


def _replaying(body: bytes, receive: Callable[[], Any]) -> Callable[[], Any]:
    pending = [{"type": "http.request", "body": body, "more_body": False}]

    async def replay() -> Any:
        if pending:
            return pending.pop()
        return await receive()

    return replay


class HttpConventions:
    """X-Request-Id, the 64 KB body cap (413 before routing or auth), a 500 for unexpected errors,
    and the JSON access log (method, path, status, duration_ms, request_id, trace_id, span_id)."""

    def __init__(self, app: Any):
        self.app = app

    async def __call__(self, scope: dict, receive: Callable[[], Any], send: Callable[[Any], Any]) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        started = time.perf_counter()
        request_id = _request_id(scope)
        seen: dict[str, Any] = {"status": 0, "trace_id": "", "span_id": ""}

        async def send_with_id(message: dict) -> None:
            if message["type"] == "http.response.start":
                if not seen["status"]:
                    seen["status"] = message["status"]
                    seen["trace_id"], seen["span_id"] = logs.span_ids()
                headers = list(message.get("headers", []))
                headers.append((b"x-request-id", request_id.encode("ascii")))
                message = {**message, "headers": headers}
            await send(message)

        try:
            body = await _buffer_body(scope, receive)
            if body is None:
                await problem(413, "Content Too Large", detail="request body is over 64 KB")(
                    scope, receive, send_with_id
                )
            else:
                await self.app(scope, _replaying(body, receive), send_with_id)
        except Exception as exc:
            logger.error("unhandled error: %s", type(exc).__name__)
            if not seen["status"]:
                seen["trace_id"], seen["span_id"] = logs.span_ids()
                await problem(500, "Internal Server Error")(scope, receive, send_with_id)
        finally:
            logs.access_logger.info(
                "request",
                extra={
                    "method": scope["method"],
                    "path": scope["path"],
                    "status": seen["status"],
                    "duration_ms": round((time.perf_counter() - started) * 1000, 3),
                    "request_id": request_id,
                    "trace_id": seen["trace_id"],
                    "span_id": seen["span_id"],
                },
            )


class _Pinger:
    """At most one ping in flight. A ping that hangs (a DynamoDB call cannot be interrupted) keeps
    the slot, so requests during the hang answer 503 without queueing more pings behind it."""

    def __init__(self, ping: Callable[[], bool]):
        self._ping = ping
        self._executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="health-ping")
        self._lock = threading.Lock()
        self._inflight: Future | None = None

    def check(self) -> bool:
        with self._lock:
            if self._inflight is not None and not self._inflight.done():
                return False
            future = self._executor.submit(self._ping)
            self._inflight = future
        try:
            return bool(future.result(timeout=PING_TIMEOUT_SECONDS))
        except Exception:
            return False


def _background(deps: Deps) -> list[tuple[str, Background]]:
    return [(name, part) for name, part in (("consumer", deps.consumer), ("worker", deps.worker)) if part is not None]


def _outage_response(exc: BaseException) -> JSONResponse | None:
    """A DynamoDB outage is a 503 with Retry-After and a fixed detail; any other error is None (re-raised)."""
    if classify(exc) is not Failure.INFRA:
        return None
    logger.warning("inbox unavailable: %s", type(exc).__name__)
    return problem(
        503,
        "Service Unavailable",
        detail="the inbox store is unavailable, retry shortly",
        headers={"Retry-After": "2"},
    )


def create_app(deps: Deps) -> FastAPI:
    settings = deps.settings

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        for _, part in _background(deps):
            part.start()
        if deps.hub is not None:
            await deps.hub.start()
        yield
        # Set first, so every background loop and every open stream sees the stop before the server waits on it.
        deps.stop_event.set()
        if deps.hub is not None:
            await deps.hub.stop()
        for name, part in _background(deps):
            stopped = await asyncio.to_thread(part.stop, STOP_TIMEOUT_SECONDS)
            if not stopped:
                logger.error("%s did not stop within %s s", name, STOP_TIMEOUT_SECONDS)
        if deps.users_client is not None:
            await deps.users_client.aclose()

    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None, lifespan=lifespan)
    app.state.settings = settings
    app.state.deps = deps
    install_problem_handlers(app)
    app.add_middleware(HttpConventions)
    pinger = _Pinger(deps.ping)

    @app.get("/health")
    def health() -> JSONResponse:
        if not pinger.check():
            return JSONResponse({"status": "down"}, status_code=503)
        if deps.consumer is not None and not deps.consumer.alive():
            return JSONResponse({"status": "down", "consumer": "stopped"}, status_code=503)
        if deps.worker is not None and not deps.worker.alive():
            return JSONResponse({"status": "down", "worker": "stopped"}, status_code=503)
        return JSONResponse({"status": "up"}, status_code=200)

    @app.get("/", response_model=None)
    async def list_notifications(
        claims: auth.Claims = Depends(auth.current_user),
        limit: str = Query("20", max_length=3, pattern=r"^[0-9]+$"),
        cursor: str | None = Query(None, max_length=512, pattern=r"^[A-Za-z0-9_-]+$"),
    ) -> JSONResponse | dict[str, Any]:
        # Digits only: int() would accept surrounding whitespace such as a newline.
        if deps.inbox is None or deps.users_client is None:
            return problem(503, "Service Unavailable")
        page_size = int(limit)
        if not 1 <= page_size <= 100:
            return problem(400, "Bad Request", detail="limit must be between 1 and 100")
        user = str(claims.user_id)
        start = None
        if cursor is not None:
            try:
                start = decode_cursor(cursor, user)
            except InvalidCursor:
                return problem(400, "Bad Request", detail="invalid cursor")
        try:
            items, next_key = await asyncio.to_thread(deps.inbox.query_page, user, page_size, start)
        except Exception as exc:
            response = _outage_response(exc)
            if response is None:
                raise
            return response
        views = [notification_json(item) for item in items]
        names = await deps.users_client.display_names([view["actor_id"] for view in views], claims.token)
        for view in views:
            view["actor_name"] = names.get(view["actor_id"])
        return {"items": views, "next_cursor": encode_cursor(next_key) if next_key else None}

    @app.post("/{notification_id}/read", response_model=None)
    async def mark_read(notification_id: str, claims: auth.Claims = Depends(auth.current_user)) -> JSONResponse | dict[str, Any]:
        if deps.inbox is None or deps.users_client is None:
            return problem(503, "Service Unavailable")
        try:
            parse_notification_id(notification_id)
        except InvalidNotificationId:
            return problem(400, "Bad Request", detail="malformed notification id")
        # The key contains the caller, so another user's id is simply not found.
        try:
            item = await asyncio.to_thread(deps.inbox.mark_read, str(claims.user_id), notification_id)
        except Exception as exc:
            response = _outage_response(exc)
            if response is None:
                raise
            return response
        if item is None:
            return problem(404, "Not Found")
        view = notification_json(item)
        names = await deps.users_client.display_names([view["actor_id"]], claims.token)
        view["actor_name"] = names.get(view["actor_id"])
        return view

    @app.get("/stream", response_model=None)
    async def stream(
        request: Request,
        claims: auth.Claims = Depends(auth.current_user),
    ) -> JSONResponse | StreamingResponse:
        if deps.hub is None or deps.inbox is None or deps.users_client is None:
            return problem(503, "Service Unavailable")
        last_event_id = request.headers.get("last-event-id")
        if last_event_id is not None:
            try:
                parse_notification_id(last_event_id)
            except InvalidNotificationId:
                return problem(400, "Bad Request", detail="Last-Event-ID must be a notification id")
        try:
            sub = deps.hub.subscribe(str(claims.user_id))
        except TooManyStreams:
            return problem(
                429,
                "Too Many Requests",
                detail=f"at most {MAX_STREAMS_PER_USER} open streams per user",
            )
        # The replay is read before the 200 is sent, so an outage here is a 503. The slot is released on every
        # failure, a cancelled request included; the generic 500 handler then answers.
        try:
            replay = await fetch_replay(deps.inbox, deps.users_client, claims, last_event_id)
        except ReplayUnavailable:
            deps.hub.unsubscribe(sub)
            return problem(400, "Bad Request", detail="Last-Event-ID can no longer be replayed")
        except BaseException as exc:
            deps.hub.unsubscribe(sub)
            response = _outage_response(exc)
            if response is None:
                raise
            return response
        body = open_stream(
            deps.hub,
            sub,
            deps.users_client,
            claims,
            replay,
            SSE_HEARTBEAT_SECONDS,
            deps.stop_event,
        )
        return StreamingResponse(
            body,
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )

    return app


def build_app() -> FastAPI:
    logs.configure_logging()
    settings = load_settings(os.environ)
    key = auth.load_public_key(settings.jwt_public_key_file)
    clients = aws.make_clients(settings)
    urls = aws.ensure_resources(clients, settings)
    valkey = aredis.Redis.from_url(settings.valkey_url, socket_connect_timeout=2, socket_timeout=2)
    users = UsersClient(
        settings.users_url,
        httpx.AsyncClient(),
        valkey,
        CircuitBreaker(failure_threshold=5, reset_timeout=10.0, clock=time.monotonic),
        asyncio.Semaphore(10),
    )
    # The consumer and the worker are threads: the sync client is used there (2 s socket timeouts).
    publisher = ValkeyPublisher(Redis.from_url(settings.valkey_url, socket_connect_timeout=2, socket_timeout=2))
    # The live listener: no socket_timeout (get_message has its own timeout), health checks find dead connections.
    hub = Hub(aredis.Redis.from_url(settings.valkey_url, socket_connect_timeout=2, health_check_interval=10))
    inbox = InboxStore(clients.dynamodb, settings.table)
    stop_event = threading.Event()
    consumer = None
    if settings.kafka_bootstrap:
        consumer = ApplicationsConsumer(
            settings,
            inbox,
            clients.sqs,
            urls.queue,
            publisher,
            kafka_consumer(settings),
            kafka_producer(settings),
            stop_event=stop_event,
        )
    else:
        logger.warning("KAFKA_BOOTSTRAP_SERVERS is not set: the applications consumer is off")
    worker = DeliveryWorker(
        clients.sqs,
        inbox,
        urls.queue,
        fail_for=settings.email_fail_for,
        stop_event=stop_event,
    )
    deps = Deps(
        key=key,
        settings=settings,
        ping=lambda: aws.table_ready(clients, settings.table),
        aws=clients,
        queue_urls=urls,
        inbox=inbox,
        users_client=users,
        publisher=publisher,
        consumer=consumer,
        worker=worker,
        hub=hub,
        stop_event=stop_event,
    )
    return create_app(deps)
