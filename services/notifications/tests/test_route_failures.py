"""A DynamoDB outage on the REST routes is a 503 with Retry-After; any other error stays a generic 500."""

import asyncio
import logging
import threading

import httpx
import pytest
from botocore.exceptions import ClientError, EndpointConnectionError
from fastapi.testclient import TestClient

from notifications.inbox import InboxStore, make_notification_id
from notifications.main import Deps, create_app
from notifications.resilience import CircuitBreaker
from notifications.users_client import UsersClient

EVENT = "3f2b1c4e-5d6a-4b7c-8d9e-0f1a2b3c4d5e"
OUTAGE_MARKER = "endpoint-marker-91c2"
SECRET_MARKER = "internal secret detail"


class FailingDynamo:
    def __init__(self, error: Exception):
        self.error = error

    def query(self, **_):
        raise self.error

    def update_item(self, **_):
        raise self.error


class _NoCache:
    async def get(self, key):
        return None

    async def set(self, *args, **kwargs):
        return None


def _users_client() -> UsersClient:
    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(404)

    return UsersClient(
        "http://users.test",
        httpx.AsyncClient(transport=httpx.MockTransport(handler)),
        _NoCache(),
        CircuitBreaker(failure_threshold=5, reset_timeout=10.0, clock=lambda: 0.0),
        asyncio.Semaphore(10),
    )


def make_client(settings, signing_key, error: Exception) -> TestClient:
    deps = Deps(
        key=signing_key.public_key(),
        settings=settings,
        ping=lambda: True,
        inbox=InboxStore(FailingDynamo(error), "t"),
        users_client=_users_client(),
        stop_event=threading.Event(),
    )
    return TestClient(create_app(deps), raise_server_exceptions=False)


def outage() -> EndpointConnectionError:
    return EndpointConnectionError(endpoint_url=f"https://127.0.0.1:9297/{OUTAGE_MARKER}")


def throttled() -> ClientError:
    return ClientError({"Error": {"Code": "ThrottlingException", "Message": OUTAGE_MARKER}, "ResponseMetadata": {"HTTPStatusCode": 400}}, "Query")


@pytest.fixture
def token(mint):
    return mint()


def _assert_fixed_503(response):
    assert response.status_code == 503
    assert response.headers["content-type"].startswith("application/problem+json")
    assert response.headers["retry-after"] == "2"
    assert response.json()["status"] == 503
    assert OUTAGE_MARKER not in response.text


def test_list_during_an_outage_is_503_with_retry_after(settings, signing_key, token, caplog):
    client = make_client(settings, signing_key, outage())
    with caplog.at_level(logging.WARNING, logger="notifications"):
        response = client.get("/", headers={"Authorization": f"Bearer {token}"})
    _assert_fixed_503(response)
    assert "EndpointConnectionError" in caplog.text
    assert OUTAGE_MARKER not in caplog.text


def test_list_throttled_is_503_with_retry_after(settings, signing_key, token):
    client = make_client(settings, signing_key, throttled())
    _assert_fixed_503(client.get("/", headers={"Authorization": f"Bearer {token}"}))


def test_mark_read_during_an_outage_is_503_with_retry_after(settings, signing_key, token):
    client = make_client(settings, signing_key, outage())
    notification = make_notification_id("2026-11-25T14:03:09Z", EVENT)
    _assert_fixed_503(client.post(f"/{notification}/read", headers={"Authorization": f"Bearer {token}"}))


def test_list_with_an_unexpected_error_is_a_generic_500(settings, signing_key, token):
    client = make_client(settings, signing_key, RuntimeError(SECRET_MARKER))
    response = client.get("/", headers={"Authorization": f"Bearer {token}"})
    assert response.status_code == 500
    assert "retry-after" not in response.headers
    assert SECRET_MARKER not in response.text


def test_mark_read_with_an_unexpected_error_is_a_generic_500(settings, signing_key, token):
    client = make_client(settings, signing_key, RuntimeError(SECRET_MARKER))
    notification = make_notification_id("2026-11-25T14:03:09Z", EVENT)
    response = client.post(f"/{notification}/read", headers={"Authorization": f"Bearer {token}"})
    assert response.status_code == 500
    assert "retry-after" not in response.headers
    assert SECRET_MARKER not in response.text
