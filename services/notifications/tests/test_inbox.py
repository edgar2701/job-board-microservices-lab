import base64
import json

import pytest

from fakes import FakeDynamo, client_error
from notifications.inbox import (
    InboxStore,
    InvalidCursor,
    InvalidNotificationId,
    decode_cursor,
    encode_cursor,
    make_notification_id,
    notification_json,
    parse_notification_id,
    utc_now_millis,
)

EVENT = "3f2b1c4e-5d6a-4b7c-8d9e-0f1a2b3c4d5e"
USER = "6f1c2a3e-1111-4222-8333-444455556666"
OTHER = "7a2d3b4f-2222-4333-8444-555566667777"
ACTOR = "1b2c3d4e-3333-4444-8555-666677778888"


def item_for(user: str, event: str, occurred: str, **extra) -> dict:
    notification_id = make_notification_id(occurred, event)
    attrs = {
        "pk": {"S": f"USER#{user}"},
        "sk": {"S": f"N#{notification_id}"},
        "event_id": {"S": event},
        "type": {"S": "application.submitted"},
        "recipient_id": {"S": user},
        "actor_id": {"S": ACTOR},
        "application_id": {"S": "a0000000-0000-4000-8000-000000000001"},
        "job_id": {"S": "b0000000-0000-4000-8000-000000000002"},
        "created_at": {"S": occurred},
        "ttl": {"N": "1893456000"},
    }
    attrs.update(extra)
    return attrs


def store_with(*items, page_cap=None):
    ddb = FakeDynamo(page_cap=page_cap)
    for item in items:
        ddb.put_item(TableName="t", Item=item)
    return ddb, InboxStore(ddb, "t")


def unmarshal_ids(items):
    return [item["sk"][2:] for item in items]


# --- ids -----------------------------------------------------------------------------------------


def test_notification_id_truncates_to_milliseconds():
    assert make_notification_id("2026-11-25T14:03:09.123987Z", EVENT) == f"20261125T140309123Z_{EVENT}"
    assert make_notification_id("2026-11-25T14:03:09Z", EVENT) == f"20261125T140309000Z_{EVENT}"
    assert make_notification_id("2026-11-25T14:03:09.5Z", EVENT) == f"20261125T140309500Z_{EVENT}"


@pytest.mark.parametrize(
    "occurred",
    ["2026-11-25T14:03:09+01:00", "2026-11-25T14:03:09.Z", "2026-11-25 14:03:09Z", "2026-13-25T14:03:09Z"],
)
def test_notification_id_rejects_non_utc_and_invalid_times(occurred):
    with pytest.raises(ValueError):
        make_notification_id(occurred, EVENT)


def test_notification_id_rejects_non_canonical_event_id():
    with pytest.raises(ValueError):
        make_notification_id("2026-11-25T14:03:09Z", EVENT.upper())


def test_notification_ids_sort_by_time():
    earlier = make_notification_id("2026-11-25T14:03:09.001Z", EVENT)
    later = make_notification_id("2026-11-25T14:03:09.002Z", OTHER)
    assert sorted([later, earlier]) == [earlier, later]


@pytest.mark.parametrize(
    "bad",
    ["", "x", f"20261125T140309123Z_{EVENT.upper()}", f"20261125T140309123Z_{EVENT}\n", "../../etc", "a" * 300],
)
def test_parse_notification_id_refuses_malformed_ids(bad):
    with pytest.raises(InvalidNotificationId):
        parse_notification_id(bad)


def test_parse_notification_id_returns_timestamp_and_event():
    assert parse_notification_id(f"20261125T140309123Z_{EVENT}") == ("20261125T140309123Z", EVENT)


def test_utc_now_millis_has_millisecond_precision_and_z():
    value = utc_now_millis()
    assert len(value) == 24 and value.endswith("Z") and value[19] == "."


# --- cursors -------------------------------------------------------------------------------------


def test_cursor_round_trips_for_its_owner():
    key = {"pk": f"USER#{USER}", "sk": f"N#{make_notification_id('2026-11-25T14:03:09Z', EVENT)}"}
    assert decode_cursor(encode_cursor(key), USER) == key


@pytest.mark.parametrize(
    "payload",
    [
        {"pk": f"USER#{OTHER}", "sk": f"N#20261125T140309000Z_{EVENT}"},
        {"pk": f"USER#{USER}"},
        {"pk": f"USER#{USER}", "sk": "N#garbage"},
        {"pk": f"USER#{USER}", "sk": f"20261125T140309000Z_{EVENT}"},
        {"pk": f"USER#{USER}", "sk": f"N#20261125T140309000Z_{EVENT}", "extra": "x"},
        {"pk": 5, "sk": f"N#20261125T140309000Z_{EVENT}"},
        ["not", "an", "object"],
    ],
)
def test_tampered_cursor_shapes_are_refused(payload):
    cursor = base64.urlsafe_b64encode(json.dumps(payload).encode()).rstrip(b"=").decode()
    with pytest.raises(InvalidCursor):
        decode_cursor(cursor, USER)


@pytest.mark.parametrize("cursor", ["", "!!!not-base64", "%0A", "eyJwayI6", "é"])
def test_garbage_cursors_are_refused(cursor):
    with pytest.raises(InvalidCursor):
        decode_cursor(cursor, USER)


def test_another_users_cursor_is_refused():
    key = {"pk": f"USER#{OTHER}", "sk": f"N#20261125T140309000Z_{EVENT}"}
    with pytest.raises(InvalidCursor):
        decode_cursor(encode_cursor(key), USER)


# --- store ---------------------------------------------------------------------------------------


def sample(user=USER, event=EVENT, occurred="2026-11-25T14:03:09Z"):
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


def test_put_if_absent_twice_gives_one_item_and_typed_values():
    ddb = FakeDynamo()
    store = InboxStore(ddb, "t")
    assert store.put_if_absent(sample()) is True
    assert store.put_if_absent(sample()) is False
    assert len(ddb.items) == 1
    stored = next(iter(ddb.items.values()))
    assert stored["ttl"] == {"N": "1893456000"}
    assert stored["pk"] == {"S": f"USER#{USER}"}


def test_query_page_is_newest_first_and_bounded_by_limit():
    times = [f"2026-11-25T14:03:0{n}Z" for n in range(5)]
    _, store = store_with(*[item_for(USER, f"{i:08x}-0000-4000-8000-00000000000{i}", t) for i, t in enumerate(times)])
    items, next_key = store.query_page(USER, 2, None)
    assert len(items) == 2
    assert items[0]["created_at"] == times[4]
    assert items[1]["created_at"] == times[3]
    assert next_key is not None


def test_query_page_has_no_next_key_when_exactly_limit_remain():
    # DynamoDB returns LastEvaluatedKey when Limit is reached even with nothing after it.
    times = [f"2026-11-25T14:03:0{n}Z" for n in range(2)]
    _, store = store_with(*[item_for(USER, f"{i:08x}-0000-4000-8000-00000000000{i}", t) for i, t in enumerate(times)])
    items, next_key = store.query_page(USER, 2, None)
    assert len(items) == 2
    assert next_key is None


@pytest.mark.parametrize("page_cap", [None, 1])
def test_cursor_walk_has_no_gaps_or_repeats(page_cap):
    events = [f"{i:08x}-0000-4000-8000-00000000000{i}" for i in range(5)]
    times = [f"2026-11-25T14:03:0{n}Z" for n in range(5)]
    _, store = store_with(*[item_for(USER, e, t) for e, t in zip(events, times)], page_cap=page_cap)
    seen: list[str] = []
    cursor = None
    for _ in range(10):
        start = decode_cursor(cursor, USER) if cursor else None
        items, next_key = store.query_page(USER, 2, start)
        seen.extend(unmarshal_ids(items))
        if next_key is None:
            break
        cursor = encode_cursor(next_key)
    expected = [make_notification_id(t, e) for e, t in reversed(list(zip(events, times)))]
    assert seen == expected


def test_other_users_items_never_appear():
    _, store = store_with(item_for(OTHER, EVENT, "2026-11-25T14:03:09Z"))
    items, next_key = store.query_page(USER, 10, None)
    assert items == [] and next_key is None


def test_mark_read_is_idempotent_and_keeps_the_first_time():
    notification = make_notification_id("2026-11-25T14:03:09Z", EVENT)
    ddb, store = store_with(item_for(USER, EVENT, "2026-11-25T14:03:09Z"))
    first = store.mark_read(USER, notification)
    assert first is not None and "read_at" in first
    again = store.mark_read(USER, notification)
    assert again["read_at"] == first["read_at"]
    assert len(ddb.items) == 1


def test_mark_read_of_unknown_or_foreign_id_returns_none_and_creates_nothing():
    notification = make_notification_id("2026-11-25T14:03:09Z", EVENT)
    ddb, store = store_with(item_for(OTHER, EVENT, "2026-11-25T14:03:09Z"))
    assert store.mark_read(USER, notification) is None
    assert store.mark_read(USER, make_notification_id("2026-11-26T00:00:00Z", OTHER)) is None
    assert len(ddb.items) == 1


def test_mark_emailed_is_true_only_for_the_first_set():
    notification = make_notification_id("2026-11-25T14:03:09Z", EVENT)
    ddb, store = store_with(item_for(USER, EVENT, "2026-11-25T14:03:09Z"))
    assert store.mark_emailed(USER, notification) is True
    assert store.mark_emailed(USER, notification) is False
    assert "emailed_at" in next(iter(ddb.items.values()))


def test_mark_emailed_on_a_missing_item_is_false_and_creates_nothing():
    ddb, store = store_with()
    assert store.mark_emailed(USER, make_notification_id("2026-11-25T14:03:09Z", EVENT)) is False
    assert ddb.items == {}


def test_query_after_returns_ascending_items_after_the_id_across_pages():
    events = [f"{i:08x}-0000-4000-8000-00000000000{i}" for i in range(4)]
    times = [f"2026-11-25T14:03:0{n}Z" for n in range(4)]
    _, store = store_with(*[item_for(USER, e, t) for e, t in zip(events, times)], page_cap=1)
    after = make_notification_id(times[0], events[0])
    got = unmarshal_ids(store.query_after(USER, after))
    assert got == [make_notification_id(t, e) for e, t in zip(events[1:], times[1:])]


def test_query_after_with_limit_returns_at_most_limit_plus_one():
    events = [f"{i:08x}-0000-4000-8000-{i:012x}" for i in range(150)]
    times = [f"2026-11-25T14:{i // 60:02d}:{i % 60:02d}Z" for i in range(150)]
    ddb, store = store_with(*[item_for(USER, e, t) for e, t in zip(events, times)], page_cap=40)
    requests: list[dict] = []
    responses: list[dict] = []
    real_query = ddb.query

    def recording_query(**kwargs):
        requests.append(kwargs)
        response = real_query(**kwargs)
        responses.append(response)
        return response

    ddb.query = recording_query
    after = make_notification_id("2026-11-25T13:00:00Z", "ffffffff-0000-4000-8000-000000000000")
    got = store.query_after(USER, after, limit=100)
    assert len(got) == 101
    assert len(requests) > 1  # the page cap forces several DynamoDB pages
    assert all("Limit" in request for request in requests)
    read = 0  # items already read before each request
    for request, response in zip(requests, responses):
        assert request["Limit"] == 101 - read
        read += len(response.get("Items", []))


def test_notification_json_is_the_one_shape_without_storage_fields():
    item = {
        "pk": "x",
        "sk": f"N#20261125T140309000Z_{EVENT}",
        "event_id": EVENT,
        "type": "application.submitted",
        "recipient_id": USER,
        "actor_id": ACTOR,
        "application_id": "a",
        "job_id": "j",
        "created_at": "2026-11-25T14:03:09.000Z",
        "ttl": 5,
    }
    view = notification_json(item)
    assert view == {
        "id": f"20261125T140309000Z_{EVENT}",
        "type": "application.submitted",
        "recipient_id": USER,
        "actor_id": ACTOR,
        "actor_name": None,
        "application_id": "a",
        "job_id": "j",
        "created_at": "2026-11-25T14:03:09.000Z",
        "read_at": None,
        "emailed_at": None,
    }
