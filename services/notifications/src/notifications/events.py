"""Envelope validation, derivation to a notification, and the failure classification.

Every poison cause lives in parse_envelope. classify() inspects the shape of an exception (botocore
type, ClientError code and HTTP status), never its class name."""

import json
import re
from dataclasses import dataclass
from datetime import UTC, datetime
from enum import StrEnum
from typing import Any

from botocore.exceptions import (
    ClientError,
    ConnectionClosedError,
    ConnectTimeoutError,
    EndpointConnectionError,
    ReadTimeoutError,
    SSLError,
)

from notifications.inbox import EVENT_ID, OCCURRED_AT, PK_PREFIX, SK_PREFIX, TTL_DAYS, make_notification_id

TRACE_ID = re.compile(r"[0-9a-f]{32}")
KNOWN_STATUS_BY_TYPE = {
    "application.submitted": "submitted",
    "application.accepted": "accepted",
    "application.rejected": "rejected",
    "application.withdrawn": "withdrawn",
}
INFRA_CODES = frozenset(
    {
        "ProvisionedThroughputExceededException",
        "ThrottlingException",
        "RequestLimitExceeded",
        "InternalServerError",
        "ServiceUnavailable",
        "ResourceNotFoundException",
        "QueueDoesNotExist",
        "AWS.SimpleQueueService.NonExistentQueue",
    }
)
INFRA_EXCEPTIONS = (EndpointConnectionError, ConnectTimeoutError, ReadTimeoutError, ConnectionClosedError, SSLError)


class PoisonMessage(ValueError):
    """A record that can never be processed. Raised with `from` the decoding error when there is one."""


class Failure(StrEnum):
    POISON = "POISON"
    RECORD = "RECORD"
    INFRA = "INFRA"


@dataclass(frozen=True)
class Envelope:
    event_id: str
    type: str
    occurred_at: str  # normalised to YYYY-MM-DDTHH:MM:SS.mmmZ
    trace_id: str | None
    data: dict[str, Any]
    application_id: str | None = None
    job_id: str | None = None
    candidate_id: str | None = None
    recruiter_id: str | None = None
    status: str | None = None


@dataclass(frozen=True)
class Notification:
    id: str
    event_id: str
    type: str
    recipient_id: str
    actor_id: str
    application_id: str
    job_id: str
    created_at: str

    def item(self) -> dict[str, Any]:
        """The stored inbox item. Absent attributes (read_at, emailed_at) are omitted, never null."""
        return {
            "pk": PK_PREFIX + self.recipient_id,
            "sk": SK_PREFIX + self.id,
            "event_id": self.event_id,
            "type": self.type,
            "recipient_id": self.recipient_id,
            "actor_id": self.actor_id,
            "application_id": self.application_id,
            "job_id": self.job_id,
            "created_at": self.created_at,
            "ttl": _epoch(self.created_at) + TTL_DAYS * 86400,
        }

    def payload(self) -> dict[str, Any]:
        """The one Notification shape (also the Valkey payload), actor_name null."""
        return {
            "id": self.id,
            "type": self.type,
            "recipient_id": self.recipient_id,
            "actor_id": self.actor_id,
            "actor_name": None,
            "application_id": self.application_id,
            "job_id": self.job_id,
            "created_at": self.created_at,
            "read_at": None,
            "emailed_at": None,
        }


def _reject_constant(name: str) -> Any:
    raise PoisonMessage(f"non-standard JSON constant {name}")


def _canonical(value: Any) -> bool:
    return isinstance(value, str) and EVENT_ID.fullmatch(value) is not None


def _normalise_occurred_at(value: Any) -> str:
    match = OCCURRED_AT.fullmatch(value) if isinstance(value, str) else None
    if match is None:
        raise PoisonMessage("occurred_at must be ISO-8601 UTC ending in Z")
    try:
        year, month, day, hour, minute, second = (int(part) for part in match.groups()[:6])
        datetime(year, month, day, hour, minute, second)
    except ValueError as exc:
        raise PoisonMessage("occurred_at is not a real time") from exc
    millis = ((match.group(7) or "") + "000")[:3]
    return f"{year:04d}-{month:02d}-{day:02d}T{hour:02d}:{minute:02d}:{second:02d}.{millis}Z"


def _decode(value: bytes | None, what: str) -> str:
    if value is None:
        raise PoisonMessage(f"null {what}")
    try:
        return value.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise PoisonMessage(f"{what} is not UTF-8") from exc


def parse_envelope(value: bytes | None, key: bytes | None) -> Envelope:
    text = _decode(value, "record value")
    key_text = _decode(key, "record key")
    try:
        body = json.loads(text, parse_constant=_reject_constant)
    except (ValueError, RecursionError) as exc:
        raise PoisonMessage("record value is not valid JSON") from exc
    if not isinstance(body, dict):
        raise PoisonMessage("record value is not a JSON object")
    for field in ("id", "type", "version", "occurred_at", "trace_id", "data"):
        if field not in body:
            raise PoisonMessage(f"envelope misses {field}")
    if not _canonical(body["id"]):
        raise PoisonMessage("envelope id is not a canonical UUID")
    if type(body["version"]) is not int or body["version"] != 1:
        raise PoisonMessage("unsupported envelope version")
    trace = body["trace_id"]
    if trace is not None and not (isinstance(trace, str) and TRACE_ID.fullmatch(trace)):
        raise PoisonMessage("trace_id is neither null nor 32 lowercase hex")
    event_type = body["type"]
    if not isinstance(event_type, str):
        raise PoisonMessage("type is not a string")
    occurred = _normalise_occurred_at(body["occurred_at"])
    data = body["data"]
    if not isinstance(data, dict):
        raise PoisonMessage("data is not a JSON object")
    if event_type not in KNOWN_STATUS_BY_TYPE:
        return Envelope(body["id"], event_type, occurred, trace, data)
    for field in ("id", "job_id", "candidate_id", "recruiter_id"):
        if not _canonical(data.get(field)):
            raise PoisonMessage(f"data.{field} is missing or not a canonical UUID")
    if key_text != data["id"]:
        raise PoisonMessage("record key differs from data.id")
    status = data.get("status")
    if status not in KNOWN_STATUS_BY_TYPE.values() or status != KNOWN_STATUS_BY_TYPE[event_type]:
        raise PoisonMessage("data.status is unknown or does not match the event type")
    return Envelope(
        event_id=body["id"],
        type=event_type,
        occurred_at=occurred,
        trace_id=trace,
        data=data,
        application_id=data["id"],
        job_id=data["job_id"],
        candidate_id=data["candidate_id"],
        recruiter_id=data["recruiter_id"],
        status=status,
    )


def to_notification(envelope: Envelope) -> Notification | None:
    if envelope.type == "application.submitted":
        recipient, actor = envelope.recruiter_id, envelope.candidate_id
    elif envelope.type in ("application.accepted", "application.rejected"):
        recipient, actor = envelope.candidate_id, envelope.recruiter_id
    elif envelope.type == "application.withdrawn":
        recipient, actor = envelope.recruiter_id, envelope.candidate_id
    else:
        return None
    return Notification(
        id=make_notification_id(envelope.occurred_at, envelope.event_id),
        event_id=envelope.event_id,
        type=envelope.type,
        recipient_id=recipient,
        actor_id=actor,
        application_id=envelope.application_id,
        job_id=envelope.job_id,
        created_at=envelope.occurred_at,
    )


def build_state_signal(envelope: Envelope) -> dict[str, str]:
    return {
        "kind": "state",
        "application_id": envelope.application_id,
        "job_id": envelope.job_id,
        "status": envelope.status,
    }


def _epoch(created_at: str) -> int:
    return int(
        datetime.strptime(created_at[:19], "%Y-%m-%dT%H:%M:%S").replace(tzinfo=UTC).timestamp()
    )


def classify(exc: BaseException) -> Failure:
    if isinstance(exc, PoisonMessage):
        return Failure.POISON
    if isinstance(exc, INFRA_EXCEPTIONS):
        return Failure.INFRA
    if isinstance(exc, ClientError):
        error = exc.response.get("Error", {})
        status = exc.response.get("ResponseMetadata", {}).get("HTTPStatusCode")
        if error.get("Code", "") in INFRA_CODES or (isinstance(status, int) and status >= 500):
            return Failure.INFRA
    return Failure.RECORD


def error_name(exc: BaseException) -> str:
    """The simple class name of the cause (the underlying decoding error for poison, else the exception)."""
    cause = exc.__cause__ if isinstance(exc, PoisonMessage) and exc.__cause__ is not None else exc
    return type(cause).__name__
