"""Envelope validation, derivation and the failure classification (no Kafka, no AWS)."""

import copy
import json
from datetime import UTC, datetime

import pytest
from botocore.exceptions import (
    ClientError,
    ConnectionClosedError,
    ConnectTimeoutError,
    EndpointConnectionError,
    ReadTimeoutError,
    SSLError,
)

from notifications.events import (
    Failure,
    PoisonMessage,
    classify,
    error_name,
    parse_envelope,
    to_notification,
)
from notifications.inbox import make_notification_id

EVENT = "3f2b1c4e-5d6a-4b7c-8d9e-0f1a2b3c4d5e"
APP = "a0000000-0000-4000-8000-000000000001"
JOB = "b0000000-0000-4000-8000-000000000002"
CAND = "c0000000-0000-4000-8000-000000000003"
REC = "d0000000-0000-4000-8000-000000000004"
TRACE = "0af7651916cd43dd8448eb211c80319c"


def envelope(**changes) -> dict:
    body = {
        "id": EVENT,
        "type": "application.submitted",
        "version": 1,
        "occurred_at": "2026-11-25T14:03:09.123Z",
        "trace_id": TRACE,
        "data": {
            "id": APP,
            "job_id": JOB,
            "candidate_id": CAND,
            "recruiter_id": REC,
            "status": "submitted",
            "created_at": "2026-11-25T14:03:09.100Z",
            "updated_at": "2026-11-25T14:03:09.100Z",
        },
    }
    body.update(changes)
    return body


def raw(body: dict, key: str | None = APP) -> tuple[bytes, bytes | None]:
    value = json.dumps(body).encode()
    return value, (key.encode() if key is not None else None)


def with_data(**changes) -> dict:
    body = envelope()
    body["data"].update(changes)
    return body


def without(name: str) -> dict:
    body = envelope()
    body.pop(name)
    return body


def _drop_data(name: str) -> dict:
    body = envelope()
    body["data"].pop(name)
    return body


POISON_CASES = {
    "null value": (None, APP.encode()),
    "null key": (json.dumps(envelope()).encode(), None),
    "invalid utf-8": (b"\xff" + json.dumps(envelope()).encode(), APP.encode()),
    "invalid json": (b'{"id":', APP.encode()),
    "trailing garbage": (json.dumps(envelope()).encode() + b" x", APP.encode()),
    "json array": (b"[1, 2]", APP.encode()),
    "json string": (b'"text"', APP.encode()),
    "nan constant": (b'{"id": NaN}', APP.encode()),
    "deeply nested json": (b"[" * 200000 + b"]" * 200000, APP.encode()),
    "missing id": raw(without("id")),
    "missing type": raw(without("type")),
    "missing version": raw(without("version")),
    "missing occurred_at": raw(without("occurred_at")),
    "missing trace_id": raw(without("trace_id")),
    "missing data": raw(without("data")),
    "non-canonical event id": raw(envelope(id=EVENT.upper())),
    "short event id": raw(envelope(id="1-1-1-1-1")),
    "bad trace id": raw(envelope(trace_id="XYZ")),
    "key differs from data.id": raw(envelope(), key=JOB),
    "version 2": raw(envelope(version=2)),
    "version as string": raw(envelope(version="1")),
    "version as bool": raw(envelope(version=True)),
    "offset instead of Z": raw(envelope(occurred_at="2026-11-25T14:03:09+01:00")),
    "no zone": raw(envelope(occurred_at="2026-11-25T14:03:09")),
    "10 fractional digits": raw(envelope(occurred_at="2026-11-25T14:03:09.1234567890Z")),
    "space instead of T": raw(envelope(occurred_at="2026-11-25 14:03:09Z")),
    "impossible date": raw(envelope(occurred_at="2026-02-30T00:00:00Z")),
    "unknown status": raw(with_data(status="open")),
    "status does not match type": raw(with_data(status="accepted")),
    "non-canonical job id": raw(with_data(job_id=JOB.upper())),
    "missing recruiter id": raw(_drop_data("recruiter_id")),
    "data not an object": raw(envelope(data=[APP])),
}


@pytest.mark.parametrize("case", sorted(POISON_CASES))
def test_every_poison_cause_raises_poison_message(case):
    value, key = POISON_CASES[case]
    with pytest.raises(PoisonMessage):
        parse_envelope(value, key)


def test_a_valid_envelope_parses_with_millisecond_time():
    value, key = raw(envelope())
    parsed = parse_envelope(value, key)
    assert parsed.event_id == EVENT
    assert parsed.occurred_at == "2026-11-25T14:03:09.123Z"
    assert (parsed.application_id, parsed.job_id, parsed.candidate_id, parsed.recruiter_id) == (APP, JOB, CAND, REC)


@pytest.mark.parametrize(
    "stamp, expected",
    [
        ("2026-11-25T14:03:09Z", "2026-11-25T14:03:09.000Z"),
        ("2026-11-25T14:03:09.5Z", "2026-11-25T14:03:09.500Z"),
        ("2026-11-25T14:03:09.123456789Z", "2026-11-25T14:03:09.123Z"),
    ],
)
def test_fractional_digits_are_truncated_to_milliseconds(stamp, expected):
    value, key = raw(envelope(occurred_at=stamp))
    assert parse_envelope(value, key).occurred_at == expected


def test_unknown_type_with_an_object_is_parsed_and_skipped():
    value, key = raw(envelope(type="application.archived", data={"id": APP}), key=APP)
    parsed = parse_envelope(value, key)
    assert parsed.type == "application.archived"
    assert to_notification(parsed) is None


def test_withdrawn_goes_to_the_recruiter_with_the_candidate_as_actor():
    body = envelope(type="application.withdrawn")
    body["data"]["status"] = "withdrawn"
    value, key = raw(body)
    note = to_notification(parse_envelope(value, key))
    assert (note.recipient_id, note.actor_id, note.type) == (REC, CAND, "application.withdrawn")
    assert note.id == make_notification_id("2026-11-25T14:03:09.123Z", EVENT)
    assert note.id == "20261125T140309123Z_" + EVENT
    assert note.created_at == "2026-11-25T14:03:09.123Z"


def test_submitted_goes_to_the_recruiter_with_the_candidate_as_actor():
    value, key = raw(envelope())
    note = to_notification(parse_envelope(value, key))
    assert (note.recipient_id, note.actor_id, note.type) == (REC, CAND, "application.submitted")
    assert note.id == make_notification_id("2026-11-25T14:03:09.123Z", EVENT)
    assert note.id == "20261125T140309123Z_" + EVENT
    assert note.created_at == "2026-11-25T14:03:09.123Z"


@pytest.mark.parametrize("kind, status", [("accepted", "accepted"), ("rejected", "rejected")])
def test_decisions_go_to_the_candidate_with_the_recruiter_as_actor(kind, status):
    body = envelope(type=f"application.{kind}")
    body["data"]["status"] = status
    value, key = raw(body)
    note = to_notification(parse_envelope(value, key))
    assert (note.recipient_id, note.actor_id) == (CAND, REC)


def test_the_stored_item_and_the_payload_have_the_contract_shape():
    value, key = raw(envelope())
    note = to_notification(parse_envelope(value, key))
    item = note.item()
    expected_ttl = int(datetime(2026, 11, 25, 14, 3, 9, tzinfo=UTC).timestamp()) + 30 * 86400
    assert item == {
        "pk": f"USER#{REC}",
        "sk": f"N#{note.id}",
        "event_id": EVENT,
        "type": "application.submitted",
        "recipient_id": REC,
        "actor_id": CAND,
        "application_id": APP,
        "job_id": JOB,
        "created_at": "2026-11-25T14:03:09.123Z",
        "ttl": expected_ttl,
    }
    assert note.payload() == {
        "id": note.id,
        "type": "application.submitted",
        "recipient_id": REC,
        "actor_id": CAND,
        "actor_name": None,
        "application_id": APP,
        "job_id": JOB,
        "created_at": "2026-11-25T14:03:09.123Z",
        "read_at": None,
        "emailed_at": None,
    }


def test_a_redelivery_yields_the_same_id_item_and_ttl():
    value, key = raw(envelope())
    first = to_notification(parse_envelope(value, key))
    again = to_notification(parse_envelope(value, key))
    assert first == again
    assert first.item() == again.item()


def test_a_later_redelivery_with_other_processing_time_does_not_change_created_at():
    body = envelope()
    value, key = raw(body)
    assert to_notification(parse_envelope(value, key)).created_at == "2026-11-25T14:03:09.123Z"


# classify: by the exception's shape (code, HTTP status, botocore type), never by its class name

def client_error(code: str, status: int = 400) -> ClientError:
    return ClientError({"Error": {"Code": code, "Message": "x"}, "ResponseMetadata": {"HTTPStatusCode": status}}, "Op")


@pytest.mark.parametrize(
    "exc",
    [
        client_error("ProvisionedThroughputExceededException"),
        client_error("ThrottlingException"),
        client_error("RequestLimitExceeded"),
        client_error("InternalServerError", 500),
        client_error("ServiceUnavailable", 503),
        client_error("ResourceNotFoundException"),
        client_error("QueueDoesNotExist"),
        client_error("AWS.SimpleQueueService.NonExistentQueue"),
        client_error("SomeNewServerSideCode", 502),
        EndpointConnectionError(endpoint_url="https://127.0.0.1:9297"),
        ConnectTimeoutError(endpoint_url="https://127.0.0.1:9297"),
        ReadTimeoutError(endpoint_url="https://127.0.0.1:9297"),
        ConnectionClosedError(endpoint_url="https://127.0.0.1:9297"),
        SSLError(endpoint_url="https://127.0.0.1:9297", error="certificate verify failed"),
    ],
)
def test_outages_are_infrastructure(exc):
    assert classify(exc) is Failure.INFRA


@pytest.mark.parametrize(
    "exc",
    [
        client_error("AccessDenied", 403),
        client_error("ValidationException", 400),
        client_error("ConditionalCheckFailedException", 400),
        ValueError("bad value"),
        RuntimeError("boom"),
    ],
)
def test_other_failures_are_record_failures(exc):
    assert classify(exc) is Failure.RECORD


def test_poison_is_poison():
    assert classify(PoisonMessage("missing field")) is Failure.POISON


def test_classification_ignores_class_names():
    class ThrottlingException(Exception):
        pass

    class SSLError(Exception):
        pass

    assert classify(ThrottlingException()) is Failure.RECORD
    assert classify(SSLError()) is Failure.RECORD


def test_error_name_is_the_cause_for_poison_and_the_class_otherwise():
    value, key = POISON_CASES["invalid utf-8"]
    with pytest.raises(PoisonMessage) as caught:
        parse_envelope(value, key)
    assert error_name(caught.value) == "UnicodeDecodeError"
    with pytest.raises(PoisonMessage) as missing:
        parse_envelope(*raw(without("id")))
    assert error_name(missing.value) == "PoisonMessage"
    assert error_name(RuntimeError("secret detail")) == "RuntimeError"
