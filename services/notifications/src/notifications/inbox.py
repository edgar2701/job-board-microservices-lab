import base64
import binascii
import json
import re
from datetime import UTC, datetime
from typing import Any

from botocore.exceptions import ClientError

PK_PREFIX = "USER#"
SK_PREFIX = "N#"
TTL_DAYS = 30
NOTIFICATION_ID = re.compile(
    r"([0-9]{8}T[0-9]{9}Z)_([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"
)
OCCURRED_AT = re.compile(r"([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\.([0-9]{1,9}))?Z")
EVENT_ID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
CURSOR = re.compile(r"[A-Za-z0-9_-]+")
MAX_CURSOR_CHARS = 512


class InvalidCursor(ValueError):
    pass


class InvalidNotificationId(ValueError):
    pass


def make_notification_id(occurred_at: str, event_id: str) -> str:
    """YYYYMMDDTHHMMSSmmmZ_<event id>: the time truncated to milliseconds, so a redelivery
    computes the same key and keys sort by time."""
    match = OCCURRED_AT.fullmatch(occurred_at) if isinstance(occurred_at, str) else None
    if match is None:
        raise ValueError("occurred_at must be an ISO-8601 UTC time ending in Z")
    if not isinstance(event_id, str) or not EVENT_ID.fullmatch(event_id):
        raise ValueError("event id must be a canonical lowercase UUID")
    year, month, day, hour, minute, second = (int(part) for part in match.groups()[:6])
    datetime(year, month, day, hour, minute, second)  # rejects impossible dates
    millis = ((match.group(7) or "") + "000")[:3]
    return f"{year:04d}{month:02d}{day:02d}T{hour:02d}{minute:02d}{second:02d}{millis}Z_{event_id}"


def parse_notification_id(notification_id: str) -> tuple[str, str]:
    match = NOTIFICATION_ID.fullmatch(notification_id) if isinstance(notification_id, str) else None
    if match is None:
        raise InvalidNotificationId("malformed notification id")
    return match.group(1), match.group(2)


def encode_cursor(key: dict[str, str]) -> str:
    raw = json.dumps({"pk": key["pk"], "sk": key["sk"]}, separators=(",", ":")).encode()
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def decode_cursor(cursor: str, user_id: str) -> dict[str, str]:
    """The DynamoDB key of the last item shown. It must belong to the caller: anything else is refused."""
    if not isinstance(cursor, str) or not cursor or len(cursor) > MAX_CURSOR_CHARS:
        raise InvalidCursor
    if not CURSOR.fullmatch(cursor):
        raise InvalidCursor
    try:
        raw = base64.urlsafe_b64decode(cursor + "=" * (-len(cursor) % 4))
        payload = json.loads(raw)
    except (ValueError, binascii.Error, UnicodeDecodeError):
        raise InvalidCursor from None
    if not isinstance(payload, dict) or set(payload) != {"pk", "sk"}:
        raise InvalidCursor
    pk, sk = payload["pk"], payload["sk"]
    if not isinstance(pk, str) or not isinstance(sk, str):
        raise InvalidCursor
    if pk != PK_PREFIX + user_id or not sk.startswith(SK_PREFIX):
        raise InvalidCursor
    try:
        parse_notification_id(sk[len(SK_PREFIX):])
    except InvalidNotificationId:
        raise InvalidCursor from None
    return {"pk": pk, "sk": sk}


def notification_json(item: dict[str, Any]) -> dict[str, Any]:
    """The one Notification shape. actor_name is filled by the read path, never stored."""
    return {
        "id": item["sk"][len(SK_PREFIX):],
        "type": item["type"],
        "recipient_id": item["recipient_id"],
        "actor_id": item["actor_id"],
        "actor_name": None,
        "application_id": item["application_id"],
        "job_id": item["job_id"],
        "created_at": item["created_at"],
        "read_at": item.get("read_at"),
        "emailed_at": item.get("emailed_at"),
    }


def utc_now_millis() -> str:
    now = datetime.now(UTC)
    return now.strftime("%Y-%m-%dT%H:%M:%S.") + f"{now.microsecond // 1000:03d}Z"


def _marshal(item: dict[str, Any]) -> dict[str, dict[str, str]]:
    out: dict[str, dict[str, str]] = {}
    for name, value in item.items():
        if isinstance(value, bool):
            raise TypeError(f"unsupported attribute type for {name}")
        if isinstance(value, int):
            out[name] = {"N": str(value)}
        elif isinstance(value, str):
            out[name] = {"S": value}
        else:
            raise TypeError(f"unsupported attribute type for {name}")
    return out


def _unmarshal(attrs: dict[str, dict[str, str]]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for name, value in attrs.items():
        out[name] = int(value["N"]) if "N" in value else value["S"]
    return out


def _key(user_id: str, notification_id: str) -> dict[str, dict[str, str]]:
    parse_notification_id(notification_id)
    return {"pk": {"S": PK_PREFIX + user_id}, "sk": {"S": SK_PREFIX + notification_id}}


def _is_condition_failure(exc: ClientError) -> bool:
    return exc.response.get("Error", {}).get("Code") == "ConditionalCheckFailedException"


class InboxStore:
    """The per-user inbox on the low-level DynamoDB client. Values are typed ({"S": ...}, {"N": ...})
    and results are plain dicts. Every write is conditional, so an update never creates a ghost item."""

    def __init__(self, dynamodb: Any, table: str):
        self._ddb = dynamodb
        self._table = table

    def put_if_absent(self, item: dict[str, Any]) -> bool:
        try:
            self._ddb.put_item(
                TableName=self._table,
                Item=_marshal(item),
                ConditionExpression="attribute_not_exists(pk)",
            )
        except ClientError as exc:
            if _is_condition_failure(exc):
                return False
            raise
        return True

    def query_page(
        self, user_id: str, limit: int, start_key: dict[str, str] | None
    ) -> tuple[list[dict[str, Any]], dict[str, str] | None]:
        """Newest first. Asks for limit + 1 so a next key exists only when more items do; the next key is
        the key of the last item returned, not DynamoDB's LastEvaluatedKey (which can point past it)."""
        pk = PK_PREFIX + user_id
        collected: list[dict[str, Any]] = []
        key = {"pk": {"S": start_key["pk"]}, "sk": {"S": start_key["sk"]}} if start_key else None
        while True:
            kwargs: dict[str, Any] = {
                "TableName": self._table,
                "KeyConditionExpression": "pk = :pk",
                "ExpressionAttributeValues": {":pk": {"S": pk}},
                "ScanIndexForward": False,
                "Limit": limit + 1 - len(collected),
            }
            if key is not None:
                kwargs["ExclusiveStartKey"] = key
            response = self._ddb.query(**kwargs)
            collected += [_unmarshal(attrs) for attrs in response.get("Items", [])]
            key = response.get("LastEvaluatedKey")
            if len(collected) > limit or not key:
                break
        page = collected[:limit]
        if len(collected) <= limit:
            return page, None
        last = page[-1]
        return page, {"pk": last["pk"], "sk": last["sk"]}

    def query_after(self, user_id: str, last_id: str, limit: int | None = None) -> list[dict[str, Any]]:
        """Ascending items after last_id, read consistently. Without limit, every page. With limit, at most
        limit + 1 items: each request asks DynamoDB only for what is still missing, and paging stops at once."""
        parse_notification_id(last_id)
        items: list[dict[str, Any]] = []
        key = None
        while True:
            kwargs: dict[str, Any] = {
                "TableName": self._table,
                "KeyConditionExpression": "pk = :pk AND sk > :after",
                "ExpressionAttributeValues": {
                    ":pk": {"S": PK_PREFIX + user_id},
                    ":after": {"S": SK_PREFIX + last_id},
                },
                "ScanIndexForward": True,
                "ConsistentRead": True,
            }
            if limit is not None:
                kwargs["Limit"] = limit + 1 - len(items)
            if key is not None:
                kwargs["ExclusiveStartKey"] = key
            response = self._ddb.query(**kwargs)
            items += [_unmarshal(attrs) for attrs in response.get("Items", [])]
            key = response.get("LastEvaluatedKey")
            if limit is not None and len(items) > limit:
                return items[: limit + 1]
            if not key:
                return items

    def mark_read(self, user_id: str, notification_id: str) -> dict[str, Any] | None:
        try:
            response = self._ddb.update_item(
                TableName=self._table,
                Key=_key(user_id, notification_id),
                UpdateExpression="SET read_at = if_not_exists(read_at, :now)",
                ConditionExpression="attribute_exists(pk)",
                ExpressionAttributeValues={":now": {"S": utc_now_millis()}},
                ReturnValues="ALL_NEW",
            )
        except ClientError as exc:
            if _is_condition_failure(exc):
                return None
            raise
        return _unmarshal(response["Attributes"])

    def mark_emailed(self, user_id: str, notification_id: str) -> bool:
        """True only when this call set emailed_at (it was absent in the old image)."""
        try:
            response = self._ddb.update_item(
                TableName=self._table,
                Key=_key(user_id, notification_id),
                UpdateExpression="SET emailed_at = if_not_exists(emailed_at, :now)",
                ConditionExpression="attribute_exists(pk)",
                ExpressionAttributeValues={":now": {"S": utc_now_millis()}},
                ReturnValues="UPDATED_OLD",
            )
        except ClientError as exc:
            if _is_condition_failure(exc):
                return False
            raise
        return "emailed_at" not in response.get("Attributes", {})
