import asyncio
import logging
import time

import httpx

from notifications.resilience import CircuitBreaker
from notifications.users_client import CACHE_PREFIX, UsersClient

BASE = "http://users.test"
TOKEN = "eyJhbGciOiJSUzI1NiJ9.reader-token-value.sig"
ID = "c0ffee00-0000-4000-8000-000000000001"
OTHER = "c0ffee00-0000-4000-8000-000000000002"


class FakeClock:
    def __init__(self):
        self.now = 0.0

    def __call__(self):
        return self.now


class UpperBoundRng:
    def uniform(self, low, high):
        return high


async def no_sleep(seconds):
    return None


class FakeCache:
    def __init__(self):
        self.data: dict[str, bytes] = {}
        self.sets: list[tuple[str, int | None]] = []

    async def get(self, key):
        return self.data.get(key)

    async def set(self, key, value, ex=None):
        self.data[key] = value.encode() if isinstance(value, str) else value
        self.sets.append((key, ex))


class BrokenCache:
    async def get(self, key):
        raise ConnectionError("valkey is down")

    async def set(self, key, value, ex=None):
        raise ConnectionError("valkey is down")


class HungCache:
    async def get(self, key):
        await asyncio.sleep(30)

    async def set(self, key, value, ex=None):
        await asyncio.sleep(30)


def make_client(handler, *, cache=None, breaker_clock=None, threshold=5, semaphore=10):
    clock = breaker_clock or FakeClock()
    breaker = CircuitBreaker(failure_threshold=threshold, reset_timeout=10.0, clock=clock, name="users")
    http = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    client = UsersClient(
        BASE,
        http,
        cache if cache is not None else FakeCache(),
        breaker,
        asyncio.Semaphore(semaphore),
        rng=UpperBoundRng(),
        sleep=no_sleep,
    )
    return client, breaker, clock


def counting(status_or_response, requests: list):
    async def handler(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        if callable(status_or_response):
            return status_or_response(request)
        return httpx.Response(status_or_response)

    return handler


def profile(user_id=ID, name="Beto Candidate"):
    return httpx.Response(200, json={"id": user_id, "display_name": name, "bio": None})


async def test_success_is_cached_and_the_second_call_makes_no_request():
    requests: list = []
    cache = FakeCache()

    async def handler(request):
        requests.append(request)
        return profile()

    client, _, _ = make_client(handler, cache=cache)
    assert await client.display_names([ID], TOKEN) == {ID: "Beto Candidate"}
    assert await client.display_names([ID], TOKEN) == {ID: "Beto Candidate"}
    assert len(requests) == 1
    assert cache.sets == [(f"{CACHE_PREFIX}{ID}", 300)]
    assert cache.data[f"{CACHE_PREFIX}{ID}"] == b"Beto Candidate"


async def test_the_reader_token_is_forwarded_and_never_logged(caplog):
    requests: list = []
    client, breaker, _ = make_client(counting(500, requests))
    with caplog.at_level(logging.DEBUG):
        await client.display_names([ID], TOKEN)
        await client.display_names([OTHER], TOKEN)  # five failed attempts: the breaker opens and logs
    assert requests and all(r.headers["authorization"] == f"Bearer {TOKEN}" for r in requests)
    assert breaker.state == "open"
    assert "circuit breaker" in caplog.text
    assert TOKEN not in caplog.text
    assert "reader-token-value" not in caplog.text


async def test_slow_users_gives_none_within_the_deadline_and_nothing_is_cached():
    async def slow(request):
        await asyncio.sleep(5)
        return profile()

    cache = FakeCache()
    client, _, _ = make_client(slow, cache=cache)
    started = time.monotonic()
    result = await client.display_names([ID], TOKEN)
    elapsed = time.monotonic() - started
    assert result == {ID: None}
    assert elapsed < 2.0
    assert cache.sets == []


async def test_5xx_on_every_attempt_is_none_after_three_attempts():
    requests: list = []
    client, breaker, _ = make_client(counting(503, requests))
    assert await client.display_names([ID], TOKEN) == {ID: None}
    assert len(requests) == 3
    assert breaker.state == "closed"


async def test_breaker_opens_and_the_next_call_makes_no_request():
    requests: list = []
    client, breaker, _ = make_client(counting(500, requests))
    await client.display_names([ID], TOKEN)  # 3 failed attempts
    await client.display_names([OTHER], TOKEN)  # the 5th failure opens; allow() refuses attempt 6
    assert len(requests) == 5
    assert breaker.state == "open"
    assert await client.display_names([ID], TOKEN) == {ID: None}
    assert len(requests) == 5


async def test_after_the_reset_timeout_one_probe_closes_the_breaker():
    state = {"fail": True}
    requests: list = []

    def respond(request):
        return httpx.Response(500) if state["fail"] else profile()

    client, breaker, clock = make_client(counting(respond, requests))
    await client.display_names([ID], TOKEN)
    await client.display_names([OTHER], TOKEN)
    assert breaker.state == "open"
    clock.now += 10.0
    state["fail"] = False
    assert await client.display_names([ID], TOKEN) == {ID: "Beto Candidate"}
    assert breaker.state == "closed"


async def test_during_half_open_exactly_one_probe_is_in_flight():
    gate = asyncio.Event()
    entered = asyncio.Event()
    requests: list = []
    state = {"probing": False}

    async def handler(request):
        requests.append(request)
        if state["probing"] and request.url.path.endswith(ID):
            entered.set()
            await gate.wait()
            return profile()
        return httpx.Response(500)

    client, breaker, clock = make_client(handler)
    await client.display_names([ID], TOKEN)  # 3 failed attempts
    await client.display_names([OTHER], TOKEN)
    assert breaker.state == "open"
    clock.now += 10.0
    state["probing"] = True
    probe = asyncio.create_task(client.display_names([ID], TOKEN))
    await asyncio.wait_for(entered.wait(), 2)
    before = len(requests)
    refused = await client.display_names([OTHER], TOKEN)
    assert refused == {OTHER: None}
    assert len(requests) == before  # no second probe while the first is in flight
    gate.set()
    assert await probe == {ID: "Beto Candidate"}
    assert breaker.state == "closed"


async def test_a_cancelled_probe_releases_the_breaker():
    entered = asyncio.Event()
    requests: list = []

    async def handler(request):
        requests.append(request)
        if len(requests) > 5:
            entered.set()
            await asyncio.Event().wait()  # never answers: the probe is cancelled
        return httpx.Response(500)

    client, breaker, clock = make_client(handler)
    await client.display_names([ID], TOKEN)
    await client.display_names([OTHER], TOKEN)
    assert breaker.state == "open"
    clock.now += 10.0
    probe = asyncio.create_task(client.display_names([ID], TOKEN))
    await asyncio.wait_for(entered.wait(), 2)
    probe.cancel()
    try:
        await probe
    except asyncio.CancelledError:
        pass
    assert breaker.state == "half-open"
    assert breaker.allow() is True  # the slot was released, not stuck


async def test_404_401_403_are_normal_answers_and_never_trip_the_breaker():
    statuses = [404, 401, 403]
    requests: list = []

    def respond(request):
        return httpx.Response(statuses[len(requests) % 3])

    client, breaker, _ = make_client(counting(respond, requests))
    for _ in range(10):
        assert await client.display_names([ID], TOKEN) == {ID: None}
    assert len(requests) == 10  # one request each: no retry for a normal answer
    assert breaker.state == "closed"


async def test_the_fallback_is_never_cached_so_recovery_shows_up_at_once():
    cache = FakeCache()
    responses = iter([500, 500, 500])
    requests: list = []

    def respond(request):
        try:
            return httpx.Response(next(responses))
        except StopIteration:
            return profile()

    client, _, _ = make_client(counting(respond, requests), cache=cache)
    assert await client.display_names([ID], TOKEN) == {ID: None}
    assert cache.data == {}
    assert await client.display_names([ID], TOKEN) == {ID: "Beto Candidate"}


async def test_valkey_errors_fail_open():
    async def handler(request):
        return profile()

    client, _, _ = make_client(handler, cache=BrokenCache())
    assert await client.display_names([ID], TOKEN) == {ID: "Beto Candidate"}


async def test_a_hung_valkey_is_bounded_and_fails_open():
    async def handler(request):
        return profile()

    client, _, _ = make_client(handler, cache=HungCache())
    started = time.monotonic()
    assert await client.display_names([ID], TOKEN) == {ID: "Beto Candidate"}
    assert time.monotonic() - started < 1.5


async def test_unique_ids_resolve_concurrently_and_the_bulkhead_caps_them_at_ten():
    in_flight = {"now": 0, "max": 0}

    async def handler(request):
        in_flight["now"] += 1
        in_flight["max"] = max(in_flight["max"], in_flight["now"])
        await asyncio.sleep(0.1)
        in_flight["now"] -= 1
        return profile(user_id=request.url.path.rsplit("/", 1)[1], name="n")

    ids = [f"c0ffee00-0000-4000-8000-{n:012d}" for n in range(12)]
    client, _, _ = make_client(handler)
    result = await client.display_names(ids, TOKEN)
    assert set(result) == set(ids)
    assert all(value == "n" for value in result.values())
    assert in_flight["max"] == 10


async def test_non_uuid_ids_are_never_sent_to_users():
    requests: list = []
    client, _, _ = make_client(counting(200, requests))
    assert await client.display_names(["../../admin", "not-a-uuid"], TOKEN) == {
        "../../admin": None,
        "not-a-uuid": None,
    }
    assert requests == []


async def test_a_200_without_a_string_display_name_is_none_and_not_cached():
    cache = FakeCache()

    async def handler(request):
        return httpx.Response(200, json={"id": ID, "display_name": 42})

    client, _, _ = make_client(handler, cache=cache)
    assert await client.display_names([ID], TOKEN) == {ID: None}
    assert cache.sets == []


async def test_a_per_call_deadline_bounds_the_call_below_the_default_budget():
    async def slow(request):
        await asyncio.sleep(5)
        return profile()

    cache = FakeCache()
    client, _, _ = make_client(slow, cache=cache)
    started = time.monotonic()
    result = await client.display_names([ID], TOKEN, deadline=0.1)
    elapsed = time.monotonic() - started
    assert result == {ID: None}
    assert elapsed < 0.5
    assert cache.sets == []
