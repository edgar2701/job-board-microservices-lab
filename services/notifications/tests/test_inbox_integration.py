"""Inbox store against the dev AWS emulator, with a unique table name removed in a cleanup."""

import os
import time
import uuid

import pytest
from botocore.exceptions import ClientError, ConnectTimeoutError, EndpointConnectionError, SSLError

from notifications.aws import make_clients
from notifications.inbox import InboxStore, decode_cursor, encode_cursor, make_notification_id
from notifications.config import Settings

pytestmark = pytest.mark.integration

REQUIRED = os.environ.get("NOTIFICATIONS_AWS_IT_REQUIRED") == "1"
ACTOR = "1b2c3d4e-3333-4444-8555-666677778888"
USER = "6f1c2a3e-1111-4222-8333-444455556666"


def _item(user, event, occurred):
    return {
        "pk": f"USER#{user}",
        "sk": f"N#{make_notification_id(occurred, event)}",
        "event_id": event,
        "type": "application.submitted",
        "recipient_id": user,
        "actor_id": ACTOR,
        "application_id": "a0000000-0000-4000-8000-000000000001",
        "job_id": "b0000000-0000-4000-8000-000000000002",
        "created_at": occurred,
        "ttl": 1893456000,
    }


@pytest.fixture
def table():
    if not os.environ.get("AWS_ENDPOINT_URL"):
        message = "AWS_ENDPOINT_URL is not set (run just notifications-test, which reads .env.host)"
        if REQUIRED:
            pytest.fail(message)
        pytest.skip(message)
    clients = make_clients(Settings(jwt_public_key_file="/dev/null", valkey_url="redis://x"))
    name = f"test-inbox-{uuid.uuid4().hex[:10]}"
    try:
        clients.dynamodb.list_tables(Limit=1)
    except (EndpointConnectionError, ConnectTimeoutError, SSLError) as exc:
        message = f"AWS emulator does not answer ({type(exc).__name__}): run just aws-up and just aws-ca"
        if REQUIRED:
            pytest.fail(message)
        pytest.skip(message)
    clients.dynamodb.create_table(
        TableName=name,
        BillingMode="PAY_PER_REQUEST",
        AttributeDefinitions=[{"AttributeName": "pk", "AttributeType": "S"}, {"AttributeName": "sk", "AttributeType": "S"}],
        KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}],
    )
    try:
        deadline = time.monotonic() + 30
        while clients.dynamodb.describe_table(TableName=name)["Table"]["TableStatus"] != "ACTIVE":
            if time.monotonic() > deadline:
                raise AssertionError("test table did not become ACTIVE")
            time.sleep(0.25)
        yield InboxStore(clients.dynamodb, name)
    finally:
        # Always runs: a test- table never outlives the test, even when the test failed.
        try:
            clients.dynamodb.delete_table(TableName=name)
        except ClientError as exc:
            if exc.response["Error"]["Code"] != "ResourceNotFoundException":
                raise
        deadline = time.monotonic() + 15
        while True:
            try:
                clients.dynamodb.describe_table(TableName=name)
            except ClientError as exc:
                if exc.response["Error"]["Code"] == "ResourceNotFoundException":
                    break
                raise
            if time.monotonic() > deadline:
                raise AssertionError(f"{name} still listed 15 s after delete")
            time.sleep(0.25)


def test_put_twice_and_paging_on_the_emulator(table):
    events = [f"{i:08x}-0000-4000-8000-00000000000{i}" for i in range(3)]
    times = [f"2026-11-25T14:03:0{n}Z" for n in range(3)]
    for event, occurred in zip(events, times):
        assert table.put_if_absent(_item(USER, event, occurred)) is True
    assert table.put_if_absent(_item(USER, events[0], times[0])) is False

    first, cursor_key = table.query_page(USER, 2, None)
    assert [item["sk"] for item in first] == [f"N#{make_notification_id(times[2], events[2])}", f"N#{make_notification_id(times[1], events[1])}"]
    assert cursor_key is not None
    second, last = table.query_page(USER, 2, decode_cursor(encode_cursor(cursor_key), USER))
    assert [item["sk"] for item in second] == [f"N#{make_notification_id(times[0], events[0])}"]
    assert last is None
    after = table.query_after(USER, make_notification_id(times[0], events[0]))
    assert [item["sk"] for item in after] == [f"N#{make_notification_id(times[1], events[1])}", f"N#{make_notification_id(times[2], events[2])}"]


def test_mark_read_and_emailed_never_upsert_and_report_the_first_set(table):
    event = "3f2b1c4e-5d6a-4b7c-8d9e-0f1a2b3c4d5e"
    occurred = "2026-11-25T14:03:09Z"
    notification = make_notification_id(occurred, event)
    assert table.mark_read(USER, notification) is None
    assert table.mark_emailed(USER, notification) is False
    assert table.query_page(USER, 10, None)[0] == []

    table.put_if_absent(_item(USER, event, occurred))
    first = table.mark_read(USER, notification)
    assert first is not None and first["read_at"]
    assert table.mark_read(USER, notification)["read_at"] == first["read_at"]
    assert table.mark_emailed(USER, notification) is True
    assert table.mark_emailed(USER, notification) is False
