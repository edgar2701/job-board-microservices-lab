"""The Users name cache against a Valkey-compatible client (fakeredis, no server, no container).

The dead-Valkey case uses a real redis client pointed at an unused localhost port, so the
connection-refused path is exercised without any running service."""

import asyncio
import socket
import time
import uuid

import fakeredis
import httpx
import redis.asyncio as aredis

from notifications.resilience import CircuitBreaker
from notifications.users_client import CACHE_PREFIX, UsersClient

TOKEN = "eyJhbGciOiJSUzI1NiJ9.reader.sig"


def make_client(cache, handler):
    breaker = CircuitBreaker(failure_threshold=5, reset_timeout=10.0, clock=time.monotonic)
    http = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return UsersClient(
        "http://users.test", http, cache, breaker, asyncio.Semaphore(10), sleep=lambda s: asyncio.sleep(0)
    )


def unused_localhost_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


async def test_the_name_is_stored_under_the_prefix_with_a_300_second_ttl():
    user = str(uuid.uuid4())
    cache = fakeredis.FakeAsyncRedis()

    async def handler(request):
        return httpx.Response(200, json={"id": user, "display_name": "Beto Candidate"})

    client = make_client(cache, handler)
    try:
        assert await client.display_names([user], TOKEN) == {user: "Beto Candidate"}
        key = f"{CACHE_PREFIX}{user}"
        assert await cache.get(key) == b"Beto Candidate"
        ttl = await cache.ttl(key)
        assert 1 <= ttl <= 300
    finally:
        await cache.delete(f"{CACHE_PREFIX}{user}")
        await cache.aclose()
        await client.aclose()


async def test_a_fallback_is_never_stored_in_valkey():
    user = str(uuid.uuid4())
    cache = fakeredis.FakeAsyncRedis()

    async def handler(request):
        return httpx.Response(500)

    client = make_client(cache, handler)
    try:
        assert await client.display_names([user], TOKEN) == {user: None}
        assert await cache.get(f"{CACHE_PREFIX}{user}") is None
    finally:
        await cache.aclose()
        await client.aclose()


async def test_a_dead_valkey_fails_open_with_the_real_client():
    user = str(uuid.uuid4())
    port = unused_localhost_port()  # nothing listens here: a real connection refused, no server needed
    cache = aredis.Redis.from_url(f"redis://:nope@127.0.0.1:{port}/0", socket_connect_timeout=0.2, socket_timeout=0.2)

    async def handler(request):
        return httpx.Response(200, json={"id": user, "display_name": "Ana Recruiter"})

    client = make_client(cache, handler)
    try:
        assert await client.display_names([user], TOKEN) == {user: "Ana Recruiter"}
    finally:
        await cache.aclose()
        await client.aclose()
