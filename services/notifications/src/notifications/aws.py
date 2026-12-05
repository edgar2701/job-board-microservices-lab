import json
import time
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

import boto3
from botocore.config import Config
from botocore.exceptions import ClientError, ConnectTimeoutError, EndpointConnectionError

from notifications.config import Settings

MAX_RECEIVE_COUNT = 3
TTL_ATTRIBUTE = "ttl"
TABLE_WAIT_POLLS = 60
TABLE_WAIT_SECONDS = 0.5
DEFAULT_DEADLINE_SECONDS = 30.0
ALREADY_EXISTS_TABLE = {"ResourceInUseException"}
ALREADY_EXISTS_QUEUE = {"QueueNameExists", "QueueAlreadyExists"}
MISSING_QUEUE = {"AWS.SimpleQueueService.NonExistentQueue", "QueueDoesNotExist"}
UNREACHABLE = (EndpointConnectionError, ConnectTimeoutError)


class AwsUnavailable(RuntimeError):
    pass


@dataclass(frozen=True)
class AwsClients:
    dynamodb: Any
    sqs: Any


@dataclass(frozen=True)
class QueueUrls:
    queue: str
    dlq: str


def make_clients(settings: Settings) -> AwsClients:
    # Endpoint, region, credentials and the CA come from the SDK environment (AWS_* in .env.host).
    config = Config(
        connect_timeout=2,
        read_timeout=5,
        retries={"mode": "standard", "total_max_attempts": 3},
    )
    session = boto3.session.Session()
    return AwsClients(
        dynamodb=session.client("dynamodb", config=config),
        sqs=session.client("sqs", config=config),
    )


def _code(exc: ClientError) -> str:
    return exc.response.get("Error", {}).get("Code", "")


def _message(exc: ClientError) -> str:
    return exc.response.get("Error", {}).get("Message", "")


def _ensure_table(ddb: Any, settings: Settings, sleep: Callable[[float], None]) -> None:
    try:
        ddb.create_table(
            TableName=settings.table,
            BillingMode="PAY_PER_REQUEST",
            AttributeDefinitions=[
                {"AttributeName": "pk", "AttributeType": "S"},
                {"AttributeName": "sk", "AttributeType": "S"},
            ],
            KeySchema=[
                {"AttributeName": "pk", "KeyType": "HASH"},
                {"AttributeName": "sk", "KeyType": "RANGE"},
            ],
        )
    except ClientError as exc:
        if _code(exc) not in ALREADY_EXISTS_TABLE:
            raise
    for _ in range(TABLE_WAIT_POLLS):
        status = ddb.describe_table(TableName=settings.table)["Table"]["TableStatus"]
        if status == "ACTIVE":
            break
        sleep(TABLE_WAIT_SECONDS)
    else:
        raise AwsUnavailable("the notifications table did not become ACTIVE")
    ttl = ddb.describe_time_to_live(TableName=settings.table)["TimeToLiveDescription"]
    if ttl.get("TimeToLiveStatus") in {"ENABLED", "ENABLING"}:
        return
    try:
        ddb.update_time_to_live(
            TableName=settings.table,
            TimeToLiveSpecification={"Enabled": True, "AttributeName": TTL_ATTRIBUTE},
        )
    except ClientError as exc:
        already = _code(exc) == "ValidationException" and "already" in _message(exc).lower()
        if not already:
            raise


def _ensure_queue(sqs: Any, name: str, attributes: dict[str, str]) -> str:
    try:
        return sqs.get_queue_url(QueueName=name)["QueueUrl"]
    except ClientError as exc:
        if _code(exc) not in MISSING_QUEUE:
            raise
    try:
        return sqs.create_queue(QueueName=name, Attributes=attributes)["QueueUrl"]
    except ClientError as exc:
        if _code(exc) not in ALREADY_EXISTS_QUEUE:
            raise
    return sqs.get_queue_url(QueueName=name)["QueueUrl"]


def _ensure_once(clients: AwsClients, settings: Settings, sleep: Callable[[float], None]) -> QueueUrls:
    _ensure_table(clients.dynamodb, settings, sleep)
    # The dead-letter queue first: the main queue's RedrivePolicy needs its ARN.
    dlq_url = _ensure_queue(clients.sqs, settings.dlq_queue_name, {})
    dlq_arn = clients.sqs.get_queue_attributes(QueueUrl=dlq_url, AttributeNames=["QueueArn"])[
        "Attributes"
    ]["QueueArn"]
    redrive = json.dumps({"deadLetterTargetArn": dlq_arn, "maxReceiveCount": MAX_RECEIVE_COUNT})
    queue_url = _ensure_queue(
        clients.sqs,
        settings.queue_name,
        {"VisibilityTimeout": str(settings.queue_visibility), "RedrivePolicy": redrive},
    )
    return QueueUrls(queue=queue_url, dlq=dlq_url)


def ensure_resources(
    clients: AwsClients,
    settings: Settings,
    *,
    sleep: Callable[[float], None] = time.sleep,
    clock: Callable[[], float] = time.monotonic,
    deadline_seconds: float = DEFAULT_DEADLINE_SECONDS,
) -> QueueUrls:
    """Create the inbox table and the delivery queues if missing. Idempotent; retries while unreachable."""
    started = clock()
    delay = 0.5
    while True:
        try:
            return _ensure_once(clients, settings, sleep)
        except UNREACHABLE:
            if clock() - started + delay > deadline_seconds:
                raise AwsUnavailable("the AWS emulator is unreachable: run just aws-up") from None
            sleep(delay)
            delay = min(delay * 2, 4.0)


def table_ready(clients: AwsClients, table: str) -> bool:
    try:
        described = clients.dynamodb.describe_table(TableName=table)
    except ClientError as exc:
        if _code(exc) == "ResourceNotFoundException":
            return False
        raise
    return described["Table"]["TableStatus"] == "ACTIVE"
