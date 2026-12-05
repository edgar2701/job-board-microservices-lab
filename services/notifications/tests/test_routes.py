import asyncio
import threading
import uuid

import httpx
import pytest

from fakes import FakeDynamo
from notifications.inbox import InboxStore, encode_cursor, make_notification_id
from notifications.main import Deps, create_app
from notifications.resilience import CircuitBreaker
from notifications.users_client import UsersClient

PROBLEM = "application/problem+json"
EVENT_A = "3f2b1c4e-5d6a-4b7c-8d9e-0f1a2b3c4d5e"
EVENT_B = "4a3c2d5f-6e7b-4c8d-9f0a-1b2c3d4e5f60"
EVENT_C = "5b4d3e6a-7f8c-4d9e-8a1b-2c3d4e5f6071"
ACTOR = "1b2c3d4e-3333-4444-8555-666677778888"
ACTOR_NAME = "Beto Candidate"


class FakeClock:
    def __init__(self):
        self.now = 0.0

    def __call__(self):
        return self.now


async def no_sleep(seconds):
    return None


def put(ddb, user, event, occurred, actor=ACTOR):
    notification = make_notification_id(occurred, event)
    ddb.put_item(
        TableName="t",
        Item={
            "pk": {"S": f"USER#{user}"},
            "sk": {"S": f"N#{notification}"},
            "event_id": {"S": event},
            "type": {"S": "application.submitted"},
            "recipient_id": {"S": user},
            "actor_id": {"S": actor},
            "application_id": {"S": "a0000000-0000-4000-8000-000000000001"},
            "job_id": {"S": "b0000000-0000-4000-8000-000000000002"},
            "created_at": {"S": occurred},
            "ttl": {"N": "1893456000"},
        },
    )
    return notification


def users_handler(*, fail=False):
    async def handler(request: httpx.Request) -> httpx.Response:
        if fail:
            return httpx.Response(500)
        user_id = request.url.path.rsplit("/", 1)[1]
        if user_id == ACTOR:
            return httpx.Response(200, json={"id": ACTOR, "display_name": ACTOR_NAME, "bio": None})
        return httpx.Response(404)

    return handler


@pytest.fixture
def world(settings, signing_key, mint):
    """Returns (client, ddb, owner_user_id, token). The app runs in-process with an ASGI transport."""
    owner = str(uuid.uuid4())
    ddb = FakeDynamo()
    users_fail = {"on": False}

    def build(fail=False):
        users_fail["on"] = fail
        handler = users_handler(fail=fail)
        client_breaker = CircuitBreaker(failure_threshold=5, reset_timeout=10.0, clock=FakeClock())
        users = UsersClient(
            "http://users.test",
            httpx.AsyncClient(transport=httpx.MockTransport(handler)),
            _NoCache(),
            client_breaker,
            asyncio.Semaphore(10),
            sleep=no_sleep,
        )
        deps = Deps(
            key=signing_key.public_key(),
            settings=settings,
            ping=lambda: True,
            inbox=InboxStore(ddb, "t"),
            users_client=users,
            stop_event=threading.Event(),
        )
        return create_app(deps)

    return build, ddb, owner, lambda: mint(set={"sub": owner, "role": "candidate"})


class _NoCache:
    async def get(self, key):
        return None

    async def set(self, key, value, ex=None):
        return None


def asgi_client(app):
    return httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test")


def auth(token):
    return {"Authorization": f"Bearer {token}"}


async def test_list_requires_a_token(world):
    build, _, _, _ = world
    async with asgi_client(build()) as client:
        response = await client.get("/")
    assert response.status_code == 401
    assert response.headers["www-authenticate"] == "Bearer"


async def test_list_is_newest_first_with_actor_names(world):
    build, ddb, owner, token = world
    older = put(ddb, owner, EVENT_A, "2026-11-25T14:03:09.000Z")
    newer = put(ddb, owner, EVENT_B, "2026-11-25T14:05:00.000Z")
    async with asgi_client(build()) as client:
        response = await client.get("/", headers=auth(token()))
    assert response.status_code == 200
    body = response.json()
    assert [item["id"] for item in body["items"]] == [newer, older]
    assert body["items"][0]["actor_name"] == ACTOR_NAME
    assert body["items"][0]["recipient_id"] == owner
    assert body["items"][0]["read_at"] is None and body["items"][0]["emailed_at"] is None
    assert body["next_cursor"] is None


async def test_names_are_null_with_200_when_users_fails(world):
    build, ddb, owner, token = world
    put(ddb, owner, EVENT_A, "2026-11-25T14:03:09.000Z")
    async with asgi_client(build(fail=True)) as client:
        response = await client.get("/", headers=auth(token()))
    assert response.status_code == 200
    assert response.json()["items"][0]["actor_name"] is None


async def test_the_cursor_walks_the_whole_inbox(world):
    build, ddb, owner, token = world
    ids = [
        put(ddb, owner, EVENT_A, "2026-11-25T14:03:01.000Z"),
        put(ddb, owner, EVENT_B, "2026-11-25T14:03:02.000Z"),
        put(ddb, owner, EVENT_C, "2026-11-25T14:03:03.000Z"),
    ]
    seen = []
    async with asgi_client(build()) as client:
        response = await client.get("/", params={"limit": 2}, headers=auth(token()))
        seen += [item["id"] for item in response.json()["items"]]
        cursor = response.json()["next_cursor"]
        assert cursor
        response = await client.get("/", params={"limit": 2, "cursor": cursor}, headers=auth(token()))
    assert seen + [item["id"] for item in response.json()["items"]] == list(reversed(ids))
    assert response.json()["next_cursor"] is None


@pytest.mark.parametrize(
    "query",
    ["limit=0", "limit=101", "limit=abc", "limit=%00", "limit=1%0A", "cursor=%00", "cursor=abc%0A", "cursor=%2B%2F"],
)
async def test_bad_limit_or_cursor_is_400_problem_json(world, query):
    build, _, _, token = world
    async with asgi_client(build()) as client:
        response = await client.get(f"/?{query}", headers=auth(token()))
    assert response.status_code == 400
    assert response.headers["content-type"].startswith(PROBLEM)
    assert response.json()["status"] == 400


async def test_another_users_cursor_is_400_and_reads_nothing(world):
    build, ddb, owner, token = world
    other = str(uuid.uuid4())
    put(ddb, other, EVENT_A, "2026-11-25T14:03:01.000Z")
    stolen = encode_cursor({"pk": f"USER#{other}", "sk": f"N#{make_notification_id('2026-11-26T00:00:00Z', EVENT_B)}"})
    async with asgi_client(build()) as client:
        response = await client.get("/", params={"cursor": stolen}, headers=auth(token()))
    assert response.status_code == 400
    assert "items" not in response.text


async def test_read_marks_the_item_and_is_idempotent(world):
    build, ddb, owner, token = world
    notification = put(ddb, owner, EVENT_A, "2026-11-25T14:03:09.000Z")
    async with asgi_client(build()) as client:
        first = await client.post(f"/{notification}/read", headers=auth(token()))
        second = await client.post(f"/{notification}/read", headers=auth(token()))
    assert first.status_code == 200 and second.status_code == 200
    assert first.json()["read_at"] is not None
    assert second.json()["read_at"] == first.json()["read_at"]
    assert first.json()["id"] == notification


async def test_read_of_another_users_or_an_unknown_id_is_404(world):
    build, ddb, owner, token = world
    other = str(uuid.uuid4())
    foreign = put(ddb, other, EVENT_A, "2026-11-25T14:03:09.000Z")
    unknown = make_notification_id("2026-11-26T00:00:00.000Z", EVENT_B)
    async with asgi_client(build()) as client:
        for notification in (foreign, unknown):
            response = await client.post(f"/{notification}/read", headers=auth(token()))
            assert response.status_code == 404
            assert response.headers["content-type"].startswith(PROBLEM)
    assert len(ddb.items) == 1


@pytest.mark.parametrize("bad", ["nonsense", "20261125T140309123Z_NOT-A-UUID", "bad%0Aid", "%00"])
async def test_malformed_read_ids_are_400(world, bad):
    build, _, _, token = world
    async with asgi_client(build()) as client:
        response = await client.post(f"/{bad}/read", headers=auth(token()))
    assert response.status_code == 400
    assert response.headers["content-type"].startswith(PROBLEM)
