"""The SSE hub (Valkey pub/sub fan-out, slots, queues, reconnect) and the stream (replay, live, heartbeat,
expiry, shutdown, disconnect), with fakes. The real uvicorn and Valkey run is in test_sse_integration.py."""

import asyncio
import json
import threading
import time
import uuid

import httpx
import pytest
from botocore.exceptions import EndpointConnectionError
from fastapi.testclient import TestClient

from notifications.auth import Claims
from notifications.inbox import InboxStore, make_notification_id
from notifications.resilience import CircuitBreaker
from notifications.sse import MAX_STREAMS_PER_USER, QUEUE_MAX, Hub, TooManyStreams, event_stream, fetch_replay
from notifications.users_client import UsersClient

OCCURRED = "2026-11-25T14:03:09.123Z"
RECIPIENT = "c0ffee00-0000-4000-8000-0000000000aa"
OTHER = "c0ffee00-0000-4000-8000-0000000000bb"
ACTOR = "1b2c3d4e-3333-4444-8555-666677778888"
ACTOR_NAME = "Beto Candidate"
TOKEN = "eyJhbGciOiJSUzI1NiJ9.reader-token.sig"
LAST = make_notification_id("2026-11-25T13:00:00.000Z", "ffffffff-0000-4000-8000-000000000000")
EV = {c: f"{c * 8}-0000-4000-8000-000000000001" for c in "abcd"}


def nid(event: str, occurred: str = OCCURRED) -> str:
    return make_notification_id(occurred, event)


def payload(event: str, occurred: str = OCCURRED, recipient: str = RECIPIENT) -> dict:
    """The Notification JSON as the consumer publishes it (actor_name null)."""
    return {
        "id": nid(event, occurred),
        "type": "application.submitted",
        "recipient_id": recipient,
        "actor_id": ACTOR,
        "actor_name": None,
        "application_id": "a0000000-0000-4000-8000-000000000001",
        "job_id": "b0000000-0000-4000-8000-000000000002",
        "created_at": occurred,
        "read_at": None,
        "emailed_at": None,
    }


def stored(event: str, occurred: str) -> dict:
    """An inbox item as query_after returns it (values already unmarshalled)."""
    return {
        "pk": f"USER#{RECIPIENT}",
        "sk": f"N#{nid(event, occurred)}",
        "type": "application.submitted",
        "recipient_id": RECIPIENT,
        "actor_id": ACTOR,
        "application_id": "a0000000-0000-4000-8000-000000000001",
        "job_id": "b0000000-0000-4000-8000-000000000002",
        "created_at": occurred,
    }


class FakeNames:
    def __init__(self):
        self.calls: list = []

    async def display_names(self, ids, token, deadline=None):
        self.calls.append((list(ids), token, deadline))
        return {user: (ACTOR_NAME if user == ACTOR else None) for user in ids}


class FakeInbox:
    def __init__(self, items=(), ready=None, release=None):
        self.items = list(items)
        self.ready = ready
        self.release = release
        self.calls: list = []

    def query_after(self, user_id, last_id):
        self.calls.append((user_id, last_id))
        if self.ready is not None:
            self.ready.set()
            self.release.wait(5)
        return [item for item in self.items if item["sk"] > f"N#{last_id}"]


def claims(exp_in: float = 3600, user: str = RECIPIENT) -> Claims:
    return Claims(user_id=uuid.UUID(user), role="recruiter", token=TOKEN, exp=int(time.time() + exp_in))


def stream(hub, sub, *, names=None, cl=None, replay=(), heartbeat=30.0, stop=None, clock=time.time):
    return event_stream(
        hub,
        sub,
        names or FakeNames(),
        cl or claims(),
        list(replay),
        heartbeat,
        stop or threading.Event(),
        clock,
    )


async def replay_for(items, *, last=LAST) -> list[dict]:
    """The replay the route would prepare for a Last-Event-ID, read before the stream starts."""
    return await fetch_replay(FakeInbox(items=items), FakeNames(), claims(), last)


class FakeClock:
    """An injectable clock: the tests move it, the stream reads it."""

    def __init__(self, now: float):
        self.now = now

    def __call__(self) -> float:
        return self.now


EXP = 1_800_000_000  # a fixed token exp (NumericDate) for the clock tests


def clock_claims(exp: int) -> Claims:
    return Claims(user_id=uuid.UUID(RECIPIENT), role="recruiter", token=TOKEN, exp=exp)


async def drain(gen, timeout: float = 3.0) -> list[str]:
    """Every chunk of a stream that must end by itself: a broken stream fails at the timeout, not hangs."""

    async def run():
        return [chunk async for chunk in gen]

    try:
        return await asyncio.wait_for(run(), timeout)
    finally:
        await gen.aclose()


def frames_of(chunks: list[str]) -> list[dict]:
    out = []
    for chunk in chunks:
        if chunk.startswith(":"):
            out.append({"comment": chunk})
            continue
        fields = dict(line.split(": ", 1) for line in chunk.strip("\n").split("\n"))
        out.append({"id": fields["id"], "event": fields["event"], "data": json.loads(fields["data"])})
    return out


async def collect(gen, count: int, timeout: float = 5.0) -> list[str]:
    out: list[str] = []

    async def run():
        async for chunk in gen:
            out.append(chunk)
            if len(out) >= count:
                return

    try:
        await asyncio.wait_for(run(), timeout)
    finally:
        await gen.aclose()
    return out


GATE = object()  # a script step: the fake waits for the test's gate before the next step


class FakePubSub:
    def __init__(self, redis):
        self.redis = redis
        self.script: list = []
        self.closed = False

    async def psubscribe(self, pattern):
        self.redis.subscribes.append(pattern)

    async def get_message(self, ignore_subscribe_messages=True, timeout=None):
        if not self.script:
            await asyncio.sleep(0.01)
            return None
        step = self.script.pop(0)
        if step is GATE:
            await self.redis.gate.wait()
            return None
        if isinstance(step, Exception):
            raise step
        return step

    async def aclose(self):
        self.closed = True


class FakeRedis:
    def __init__(self, scripts=()):
        self.subscribes: list[str] = []
        self.scripts = list(scripts)
        self.pubsubs: list[FakePubSub] = []
        self.gate = asyncio.Event()

    def pubsub(self):
        pubsub = FakePubSub(self)
        pubsub.script = self.scripts.pop(0) if self.scripts else []
        self.pubsubs.append(pubsub)
        return pubsub


def pmessage(user: str, body: dict) -> dict:
    """Valkey pmessage fields arrive as bytes (no decode_responses)."""
    return {
        "type": "pmessage",
        "pattern": b"notifications:user:*",
        "channel": f"notifications:user:{user}".encode(),
        "data": json.dumps(body).encode(),
    }


# The hub: fan-out, slots, queues, reconnect.


async def test_a_live_event_reaches_the_subscriber_of_that_user_only():
    hub = Hub(FakeRedis())
    mine = hub.subscribe(RECIPIENT)
    theirs = hub.subscribe(OTHER)
    hub.dispatch(RECIPIENT, payload(EV["a"]))
    assert (await asyncio.wait_for(mine.queue.get(), 1))["id"] == nid(EV["a"])
    assert theirs.queue.empty()


def test_five_streams_per_user_the_sixth_is_refused_and_a_release_frees_one_slot():
    hub = Hub(FakeRedis())
    assert MAX_STREAMS_PER_USER == 5
    subs = [hub.subscribe(RECIPIENT) for _ in range(MAX_STREAMS_PER_USER)]
    with pytest.raises(TooManyStreams):
        hub.subscribe(RECIPIENT)
    hub.subscribe(OTHER)  # the limit is per user
    hub.unsubscribe(subs[0])
    hub.unsubscribe(subs[0])  # idempotent: one slot back, not two
    assert hub.streams(RECIPIENT) == MAX_STREAMS_PER_USER - 1
    hub.subscribe(RECIPIENT)
    with pytest.raises(TooManyStreams):
        hub.subscribe(RECIPIENT)


async def test_a_full_queue_closes_the_subscription_and_later_events_are_not_queued():
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    for n in range(QUEUE_MAX):
        hub.dispatch(RECIPIENT, payload(EV["a"], occurred=f"2026-11-25T14:03:09.{n:03d}Z"))
    assert sub.queue.qsize() == QUEUE_MAX
    assert not sub.closed.is_set()
    hub.dispatch(RECIPIENT, payload(EV["b"]))
    assert sub.closed.is_set()
    assert sub.queue.qsize() == QUEUE_MAX


async def test_the_listener_closes_every_subscription_made_before_a_reconnect():
    redis = FakeRedis(
        scripts=[
            [GATE, pmessage(RECIPIENT, payload(EV["a"])), ConnectionError("valkey restarted")],
            [pmessage(RECIPIENT, payload(EV["b"]))],
        ]
    )
    hub = Hub(redis, backoff_start=0.01, backoff_cap=0.02)
    await hub.start()
    try:
        for _ in range(200):
            if redis.subscribes:
                break
            await asyncio.sleep(0.01)
        sub = hub.subscribe(RECIPIENT)  # made after the first connection was confirmed
        redis.gate.set()
        first = await asyncio.wait_for(sub.queue.get(), 2)
        assert first["id"] == nid(EV["a"])
        for _ in range(300):
            if len(redis.subscribes) == 2 and sub.closed.is_set():
                break
            await asyncio.sleep(0.01)
        assert len(redis.subscribes) == 2
        assert sub.closed.is_set()  # closed on the reconnect, so the client resumes with Last-Event-ID
    finally:
        await hub.stop()
    assert all(p.closed for p in redis.pubsubs)


async def test_a_pmessage_with_byte_fields_is_fanned_out_by_the_user_in_its_channel():
    redis = FakeRedis(scripts=[[GATE, pmessage(RECIPIENT, payload(EV["c"]))]])
    hub = Hub(redis, backoff_start=0.01, backoff_cap=0.02)
    await hub.start()
    try:
        for _ in range(200):
            if redis.subscribes:
                break
            await asyncio.sleep(0.01)
        sub = hub.subscribe(RECIPIENT)
        redis.gate.set()
        got = await asyncio.wait_for(sub.queue.get(), 2)
    finally:
        await hub.stop()
    assert got["id"] == nid(EV["c"])


# The stream: frames, replay, heartbeat, expiry, shutdown, disconnect.


async def test_a_live_event_is_a_frame_with_id_event_and_the_actor_name_filled():
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    names = FakeNames()
    gen = stream(hub, sub, names=names)
    hub.dispatch(RECIPIENT, payload(EV["a"]))
    (chunk,) = await collect(gen, 1)
    assert chunk.startswith(f"id: {nid(EV['a'])}\nevent: notification\ndata: ")
    assert chunk.endswith("\n\n")
    (frame,) = frames_of([chunk])
    assert frame["data"]["actor_name"] == ACTOR_NAME
    assert names.calls == [([ACTOR], TOKEN, 1.5)]
    assert hub.streams(RECIPIENT) == 0  # the stream released its slot when it ended


async def test_a_quiet_stream_sends_a_heartbeat_comment_on_the_interval():
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    (chunk,) = await collect(stream(hub, sub, heartbeat=0.05), 1, timeout=2)
    assert chunk == ": ping\n\n"


async def test_replay_then_live_without_a_gap_or_a_duplicate_when_a_live_event_arrives_during_the_replay():
    ready, release = threading.Event(), threading.Event()
    a, b = stored(EV["a"], "2026-11-25T14:00:00.000Z"), stored(EV["b"], "2026-11-25T14:01:00.000Z")
    inbox = FakeInbox(items=[a, b], ready=ready, release=release)
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    replay_task = asyncio.create_task(fetch_replay(inbox, FakeNames(), claims(), LAST))
    await asyncio.to_thread(ready.wait, 5)
    # Forced ordering: while the replay query runs, B (already in the replay) and C (new) reach the live queue.
    hub.dispatch(RECIPIENT, payload(EV["b"], occurred="2026-11-25T14:01:00.000Z"))
    hub.dispatch(RECIPIENT, payload(EV["c"], occurred="2026-11-25T14:02:00.000Z"))
    release.set()
    gen = stream(hub, sub, replay=await replay_task)
    ids = [f["id"] for f in frames_of(await collect(gen, 3))]
    assert ids == [a["sk"][2:], b["sk"][2:], nid(EV["c"], "2026-11-25T14:02:00.000Z")]
    assert inbox.calls == [(RECIPIENT, LAST)]


async def test_an_out_of_order_live_event_older_than_a_replayed_one_is_still_delivered():
    b = stored(EV["b"], "2026-11-25T14:05:00.000Z")
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    gen = stream(hub, sub, replay=await replay_for([b]))
    hub.dispatch(RECIPIENT, payload(EV["a"], occurred="2026-11-25T14:00:00.000Z"))  # older id, arrives late
    ids = [f["id"] for f in frames_of(await collect(gen, 2))]
    assert ids == [b["sk"][2:], nid(EV["a"], "2026-11-25T14:00:00.000Z")]


async def test_the_stream_ends_when_the_token_expires_and_releases_the_slot():
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    started = time.monotonic()
    chunks = await drain(stream(hub, sub, cl=claims(exp_in=1), heartbeat=30), timeout=3)
    assert chunks == []
    assert time.monotonic() - started < 3
    assert hub.streams(RECIPIENT) == 0


async def test_a_connect_past_exp_with_last_event_id_sends_no_replay_and_ends_at_once():
    # Auth accepts a token up to 30 s past exp at connect (leeway); such a stream connects and sends nothing.
    clock = FakeClock(EXP + 10)
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    inbox = FakeInbox(items=[stored(EV["a"], "2026-11-25T14:00:00.000Z")])
    replay = await fetch_replay(inbox, FakeNames(), clock_claims(EXP), LAST, clock)
    assert replay == []
    assert inbox.calls == []  # not even queried
    assert await drain(stream(hub, sub, replay=replay, cl=clock_claims(EXP), clock=clock)) == []
    assert hub.streams(RECIPIENT) == 0


class SlowNames(FakeNames):
    """Users answers only after the clock has passed exp."""

    def __init__(self, clock: FakeClock, answer_at: float):
        super().__init__()
        self.clock = clock
        self.answer_at = answer_at

    async def display_names(self, ids, token, deadline=None):
        self.clock.now = self.answer_at
        return await super().display_names(ids, token, deadline)


async def test_a_live_frame_whose_names_resolve_after_exp_is_not_sent():
    clock = FakeClock(EXP - 5)
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    names = SlowNames(clock, answer_at=EXP + 1)
    gen = stream(hub, sub, names=names, cl=clock_claims(EXP), heartbeat=30, clock=clock)
    hub.dispatch(RECIPIENT, payload(EV["a"]))  # drained before exp; the names come back after it
    assert await drain(gen) == []
    assert len(names.calls) == 1  # the names were asked for, and the frame still was not sent
    assert hub.streams(RECIPIENT) == 0


async def test_the_stream_ends_at_shutdown_and_releases_the_slot():
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    stop = threading.Event()
    task = asyncio.create_task(collect(stream(hub, sub, stop=stop), 5, timeout=5))
    await asyncio.sleep(0.05)
    stop.set()
    assert await asyncio.wait_for(task, 3) == []
    assert hub.streams(RECIPIENT) == 0


async def test_a_disconnect_cancels_the_stream_and_releases_its_slot():
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    gen = stream(hub, sub, heartbeat=30)
    task = asyncio.create_task(gen.__anext__())
    await asyncio.sleep(0.05)
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    await gen.aclose()
    assert hub.streams(RECIPIENT) == 0
    assert [hub.subscribe(RECIPIENT) for _ in range(MAX_STREAMS_PER_USER)]


async def test_a_full_queue_ends_the_stream_after_its_queued_frames_are_sent():
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    for n in range(QUEUE_MAX + 1):
        hub.dispatch(RECIPIENT, payload(EV["a"], occurred=f"2026-11-25T14:03:09.{n:03d}Z"))
    chunks = [chunk async for chunk in stream(hub, sub, heartbeat=30)]
    assert len(chunks) == QUEUE_MAX


async def test_names_fall_back_to_null_within_the_stream_budget_when_users_is_slow():
    async def slow(request):
        await asyncio.sleep(5)
        return httpx.Response(200, json={"display_name": ACTOR_NAME})

    breaker = CircuitBreaker(failure_threshold=5, reset_timeout=10.0, clock=time.monotonic)
    users = UsersClient(
        "http://users.test",
        httpx.AsyncClient(transport=httpx.MockTransport(slow)),
        _NoCache(),
        breaker,
        asyncio.Semaphore(10),
    )
    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    gen = stream(hub, sub, names=users, heartbeat=30)
    hub.dispatch(RECIPIENT, payload(EV["a"]))
    started = time.monotonic()
    (chunk,) = await collect(gen, 1, timeout=4)
    assert time.monotonic() - started < 2.5
    assert frames_of([chunk])[0]["data"]["actor_name"] is None


class _NoCache:
    async def get(self, key):
        return None

    async def set(self, key, value, ex=None):
        return None


# The route: the 400, 401 and 429 answers (the streaming answer is in test_sse_integration.py).


@pytest.fixture
def stream_app(make_app):
    hub = Hub(FakeRedis())
    return make_app(hub=hub, inbox=FakeInbox(), users_client=FakeNames()), hub


def test_the_stream_requires_a_token(stream_app):
    app, _ = stream_app
    assert TestClient(app).get("/stream").status_code == 401


def test_a_malformed_last_event_id_is_400_problem_json(stream_app, mint):
    app, hub = stream_app
    token = mint(set={"sub": RECIPIENT})
    response = TestClient(app).get(
        "/stream", headers={"Authorization": f"Bearer {token}", "Last-Event-ID": "not-an-id"}
    )
    assert response.status_code == 400
    assert response.headers["content-type"].startswith("application/problem+json")
    assert hub.streams(RECIPIENT) == 0


def test_the_sixth_stream_of_a_user_is_429_problem_json(stream_app, mint):
    app, hub = stream_app
    for _ in range(MAX_STREAMS_PER_USER):
        hub.subscribe(RECIPIENT)
    token = mint(set={"sub": RECIPIENT})
    response = TestClient(app).get("/stream", headers={"Authorization": f"Bearer {token}"})
    assert response.status_code == 429
    assert response.headers["content-type"].startswith("application/problem+json")


async def test_a_stream_dropped_before_its_first_frame_still_releases_its_slot():
    # The generator never started, so its finally cannot run: the slot must be released when it is dropped.
    import gc

    from notifications.sse import open_stream

    hub = Hub(FakeRedis())
    sub = hub.subscribe(RECIPIENT)
    body = open_stream(hub, sub, FakeNames(), claims(), [], 30.0, threading.Event())
    assert hub.streams(RECIPIENT) == 1
    del body
    gc.collect()
    assert hub.streams(RECIPIENT) == 0


class FailingQuery:
    """A DynamoDB client whose every query fails; the marker must never reach a response body."""

    def __init__(self, error: Exception):
        self.error = error

    def query(self, **_):
        raise self.error


OUTAGE_MARKER = "endpoint-marker-7d1e"


def test_a_dynamodb_outage_on_the_replay_is_503_before_the_stream_opens_and_frees_the_slot(make_app, mint):
    outage = EndpointConnectionError(endpoint_url=f"https://127.0.0.1:9297/{OUTAGE_MARKER}")
    hub = Hub(FakeRedis())
    app = make_app(hub=hub, inbox=InboxStore(FailingQuery(outage), "t"), users_client=FakeNames())
    token = mint(set={"sub": RECIPIENT})
    response = TestClient(app, raise_server_exceptions=False).get(
        "/stream", headers={"Authorization": f"Bearer {token}", "Last-Event-ID": nid(EV["a"])}
    )
    assert response.status_code == 503
    assert response.headers["retry-after"] == "2"
    assert response.headers["content-type"].startswith("application/problem+json")
    assert OUTAGE_MARKER not in response.text
    assert hub.streams(RECIPIENT) == 0
    assert [hub.subscribe(RECIPIENT) for _ in range(MAX_STREAMS_PER_USER)]  # the slot was released


def test_a_generic_error_on_the_replay_is_500_and_frees_the_slot(make_app, mint):
    hub = Hub(FakeRedis())
    app = make_app(hub=hub, inbox=InboxStore(FailingQuery(RuntimeError("internal secret detail")), "t"), users_client=FakeNames())
    token = mint(set={"sub": RECIPIENT})
    response = TestClient(app, raise_server_exceptions=False).get(
        "/stream", headers={"Authorization": f"Bearer {token}", "Last-Event-ID": nid(EV["a"])}
    )
    assert response.status_code == 500
    assert "internal secret detail" not in response.text
    assert hub.streams(RECIPIENT) == 0
    assert [hub.subscribe(RECIPIENT) for _ in range(MAX_STREAMS_PER_USER)]
