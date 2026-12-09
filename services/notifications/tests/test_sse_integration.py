"""The stream over real HTTP: uvicorn on a free port, a Valkey container, the dev AWS emulator with unique
table and queue names (removed in a cleanup that runs even on failure). Events go through the consumer's
process path (inbox put, delivery enqueue, live publish); Kafka is not needed for this test.

Skips loudly when the emulator does not answer; fails when NOTIFICATIONS_AWS_IT_REQUIRED=1."""

import asyncio
import json
import os
import secrets
import socket
import threading
import time
import uuid
from datetime import UTC, datetime
from types import SimpleNamespace

import httpx
import pytest
import redis.asyncio as aredis
import uvicorn
from botocore.exceptions import ConnectTimeoutError, EndpointConnectionError, SSLError
from redis import Redis
from redis.exceptions import RedisError
from testcontainers.core.container import DockerContainer

from fakes import FakeMessage
from notifications.aws import ensure_resources, make_clients
from notifications.consumer import ApplicationsConsumer, ValkeyPublisher
from notifications.inbox import InboxStore, make_notification_id
from notifications.main import Deps, create_app
from notifications.resilience import CircuitBreaker
from notifications.sse import Hub
from notifications.users_client import UsersClient
from test_aws_integration import cleanup_resources

pytestmark = pytest.mark.integration


@pytest.fixture(scope="session")
def valkey_url():
    """A real Valkey in a container: this is an integration-tier test, so Docker is expected here.
    The default tier (`just notifications-test`) never reaches this module's fixtures."""
    password = secrets.token_urlsafe(16)
    container = (
        DockerContainer("valkey/valkey:8.0-alpine")
        .with_command(f"valkey-server --requirepass {password}")
        .with_exposed_ports(6379)
    )
    with container:
        host = container.get_container_host_ip()
        port = int(container.get_exposed_port(6379))
        url = f"redis://:{password}@{host}:{port}/0"
        deadline = time.monotonic() + 30
        while True:
            try:
                if Redis.from_url(url, socket_timeout=2).ping():
                    break
            except RedisError:
                pass
            if time.monotonic() > deadline:
                raise RuntimeError("valkey did not answer PING")
            time.sleep(0.25)
        yield url

REQUIRED = os.environ.get("NOTIFICATIONS_AWS_IT_REQUIRED") == "1"
RECIPIENT = str(uuid.uuid4())
CANDIDATE = "1b2c3d4e-3333-4444-8555-666677778888"
CANDIDATE_NAME = "Beto Candidate"
JOB = "b0000000-0000-4000-8000-000000000002"
# The replay retention counts from now: the events are one day old, so a fixed date would age out of it.
OCCURRED = [
    datetime.fromtimestamp(time.time() - 86400 + n, UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    for n in range(3)
]


def envelope(event: str, app: str, occurred: str) -> bytes:
    return json.dumps(
        {
            "id": event,
            "type": "application.submitted",
            "version": 1,
            "occurred_at": occurred,
            "trace_id": None,
            "data": {
                "id": app,
                "job_id": JOB,
                "candidate_id": CANDIDATE,
                "recruiter_id": RECIPIENT,
                "status": "submitted",
                "created_at": occurred,
                "updated_at": occurred,
            },
        }
    ).encode()


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


class MockUsers:
    async def __call__(self, request: httpx.Request) -> httpx.Response:
        user = request.url.path.rsplit("/", 1)[1]
        if user == CANDIDATE:
            return httpx.Response(200, json={"id": CANDIDATE, "display_name": CANDIDATE_NAME, "bio": None})
        return httpx.Response(404)


class NoCache:
    async def get(self, key):
        return None

    async def set(self, key, value, ex=None):
        return None


@pytest.fixture
def live(make_settings, signing_key, valkey_url):
    if not os.environ.get("AWS_ENDPOINT_URL"):
        message = "AWS_ENDPOINT_URL is not set (run just notifications-test, which reads .env.host)"
        if REQUIRED:
            pytest.fail(message)
        pytest.skip(message)
    suffix = uuid.uuid4().hex[:10]
    settings = make_settings(
        valkey_url=valkey_url,
        table=f"test-sse-{suffix}",
        queue_name=f"test-sse-{suffix}-send",
        dlq_queue_name=f"test-sse-{suffix}-send-dlq",
        queue_visibility=2,
    )
    clients = make_clients(settings)
    try:
        clients.dynamodb.list_tables(Limit=1)
    except (EndpointConnectionError, ConnectTimeoutError, SSLError) as exc:
        message = f"AWS emulator does not answer ({type(exc).__name__}): run just aws-up and just aws-ca"
        if REQUIRED:
            pytest.fail(message)
        pytest.skip(message)
    state = SimpleNamespace(settings=settings, clients=clients, server=None, thread=None)
    try:
        urls = ensure_resources(clients, settings)
        inbox = InboxStore(clients.dynamodb, settings.table)
        hub = Hub(aredis.Redis.from_url(valkey_url, socket_connect_timeout=2, health_check_interval=10))
        users = UsersClient(
            "http://users.test",
            httpx.AsyncClient(transport=httpx.MockTransport(MockUsers())),
            NoCache(),
            CircuitBreaker(failure_threshold=5, reset_timeout=10.0, clock=lambda: 0.0),
            asyncio.Semaphore(10),
        )
        publisher = ValkeyPublisher(Redis.from_url(valkey_url, socket_connect_timeout=2, socket_timeout=2))
        state.consumer = ApplicationsConsumer(settings, inbox, clients.sqs, urls.queue, publisher, None, None)
        state.hub = hub
        deps = Deps(
            key=signing_key.public_key(),
            settings=settings,
            ping=lambda: True,
            inbox=inbox,
            users_client=users,
            hub=hub,
        )
        app = create_app(deps)
        state.port = free_port()
        config = uvicorn.Config(app, host="127.0.0.1", port=state.port, log_level="warning", lifespan="on")
        state.server = uvicorn.Server(config)
        state.thread = threading.Thread(target=state.server.run, name="sse-it-server", daemon=True)
        state.thread.start()
        for _ in range(500):
            if state.server.started:
                break
            time.sleep(0.02)
        assert state.server.started, "the test server did not start"
        yield state
    finally:
        # Always runs: stop the server, then delete the unique table and queues.
        if state.server is not None:
            state.server.should_exit = True
            if state.thread is not None:
                state.thread.join(10)
        failures = cleanup_resources(clients, settings)
        assert not failures, f"test cleanup steps failed: {failures}"


async def publish(state, event: str, app: str, occurred: str) -> str:
    """The consumer's process path, run in a thread (boto3 and the sync Valkey client block)."""
    await asyncio.to_thread(state.consumer.process, FakeMessage(envelope(event, app, occurred), key=app.encode()))
    return make_notification_id(occurred, event)


async def wait_for(predicate, seconds: float = 10.0):
    for _ in range(int(seconds / 0.05)):
        if predicate():
            return
        await asyncio.sleep(0.05)
    raise AssertionError("timed out")


async def read_frame(lines) -> dict:
    """The next data frame of an SSE stream (comments are skipped)."""
    fields: dict[str, str] = {}
    async for line in lines:
        if line == "":
            # A state frame has no id and is not a notification: the readers here want notifications only.
            if fields.get("event") == "state":
                fields = {}
                continue
            if fields:
                return {"id": fields["id"], "event": fields["event"], "data": json.loads(fields["data"])}
            continue
        if line.startswith(":"):
            continue
        name, _, value = line.partition(": ")
        fields[name] = value
    raise AssertionError("the stream ended before a frame")


async def test_live_frames_arrive_over_real_http_and_a_reconnect_replays_the_gap_then_goes_live(live, mint):
    token = mint(set={"sub": RECIPIENT, "role": "recruiter"})
    base = f"http://127.0.0.1:{live.port}"
    headers = {"Authorization": f"Bearer {token}"}
    apps = [str(uuid.uuid4()) for _ in range(3)]
    events = [str(uuid.uuid4()) for _ in range(3)]
    await wait_for(lambda: live.hub.connected)

    async with httpx.AsyncClient(timeout=httpx.Timeout(15.0)) as client:
        async with client.stream("GET", f"{base}/stream", headers=headers) as response:
            assert response.status_code == 200
            assert response.headers["content-type"].startswith("text/event-stream")
            assert response.headers["cache-control"] == "no-cache"
            assert response.headers["x-accel-buffering"] == "no"
            lines = response.aiter_lines()
            await wait_for(lambda: live.hub.streams(RECIPIENT) == 1)
            first_id = await publish(live, events[0], apps[0], OCCURRED[0])
            frame = await asyncio.wait_for(read_frame(lines), 10)
            assert frame["id"] == first_id
            assert frame["event"] == "notification"
            assert frame["data"]["actor_name"] == CANDIDATE_NAME
            assert frame["data"]["recipient_id"] == RECIPIENT

        # Disconnected: the second event is in the inbox and not on any stream.
        second_id = await publish(live, events[1], apps[1], OCCURRED[1])
        await wait_for(lambda: live.hub.streams(RECIPIENT) == 0)

        # Reconnect with Last-Event-ID: the replay yields the second event, not the first; then live.
        async with client.stream(
            "GET", f"{base}/stream", headers={**headers, "Last-Event-ID": first_id}
        ) as response:
            assert response.status_code == 200
            lines = response.aiter_lines()
            replayed = await asyncio.wait_for(read_frame(lines), 10)
            assert replayed["id"] == second_id
            await wait_for(lambda: live.hub.streams(RECIPIENT) == 1)
            third_id = await publish(live, events[2], apps[2], OCCURRED[2])
            live_frame = await asyncio.wait_for(read_frame(lines), 10)
            assert live_frame["id"] == third_id
    await wait_for(lambda: live.hub.streams(RECIPIENT) == 0)


async def test_a_malformed_last_event_id_is_refused_over_http(live, mint):
    token = mint(set={"sub": RECIPIENT, "role": "recruiter"})
    async with httpx.AsyncClient(timeout=10) as client:
        response = await client.get(
            f"http://127.0.0.1:{live.port}/stream",
            headers={"Authorization": f"Bearer {token}", "Last-Event-ID": "nope"},
        )
    assert response.status_code == 400
    assert response.headers["content-type"].startswith("application/problem+json")
