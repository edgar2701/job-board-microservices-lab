"""Runs against the dev AWS emulator (just aws-up). Names are unique per test and always removed."""

import json
import os
import time
import uuid

import pytest
from botocore.exceptions import ClientError, ConnectTimeoutError, EndpointConnectionError, SSLError

import logging

from notifications.aws import AwsClients, ensure_resources, make_clients

LOG = logging.getLogger("notifications.tests")
GONE_QUEUE = {"AWS.SimpleQueueService.NonExistentQueue", "QueueDoesNotExist"}
GONE_TABLE = {"ResourceNotFoundException"}
pytestmark = pytest.mark.integration

REQUIRED = os.environ.get("NOTIFICATIONS_AWS_IT_REQUIRED") == "1"


def _code(exc: ClientError) -> str:
    return exc.response.get("Error", {}).get("Code", "")


def _delete_queue(sqs, name: str) -> None:
    try:
        url = sqs.get_queue_url(QueueName=name)["QueueUrl"]
    except ClientError as exc:
        if _code(exc) in GONE_QUEUE:
            return
        raise
    sqs.delete_queue(QueueUrl=url)


def cleanup_resources(clients, settings, *, wait_seconds: float = 15.0) -> list[str]:
    """Deletes the test queues, the table and waits for the table to go. Each step runs on its own:
    a failure is logged and recorded, and the next step is still attempted. Returns the failed steps."""
    failures: list[str] = []

    def step(name, action):
        try:
            action()
        except Exception as exc:
            failures.append(name)
            LOG.error("test cleanup step %s failed: %s", name, type(exc).__name__)

    def delete_table():
        try:
            clients.dynamodb.delete_table(TableName=settings.table)
        except ClientError as exc:
            if _code(exc) not in GONE_TABLE:
                raise

    for name in (settings.dlq_queue_name, settings.queue_name):
        step(f"delete queue {name}", lambda name=name: _delete_queue(clients.sqs, name))
    step("delete table", delete_table)
    step("wait for table gone", lambda: _wait_table_gone(clients, settings.table, wait_seconds))
    return failures


def _wait_table_gone(clients, table: str, seconds: float = 15.0) -> None:
    # The emulator lists a deleted table for a short while (measured), so wait for it to disappear.
    deadline = time.monotonic() + seconds
    while True:
        try:
            clients.dynamodb.describe_table(TableName=table)
        except ClientError as exc:
            if _code(exc) in GONE_TABLE:
                return
            raise
        if time.monotonic() > deadline:
            raise AssertionError(f"test table {table} still exists {seconds:.0f} s after delete")
        time.sleep(0.25)


@pytest.fixture
def it_settings(make_settings):
    suffix = uuid.uuid4().hex[:10]
    return make_settings(
        table=f"test-notif-{suffix}",
        queue_name=f"test-notif-{suffix}-send",
        dlq_queue_name=f"test-notif-{suffix}-send-dlq",
        queue_visibility=2,
    )


@pytest.fixture
def aws(it_settings):
    if not os.environ.get("AWS_ENDPOINT_URL"):
        message = "AWS_ENDPOINT_URL is not set (run just notifications-test, which reads .env.host)"
        if REQUIRED:
            pytest.fail(message)
        pytest.skip(message)
    clients = make_clients(it_settings)
    try:
        clients.dynamodb.list_tables(Limit=1)
    except (EndpointConnectionError, ConnectTimeoutError, SSLError) as exc:
        message = f"AWS emulator does not answer ({type(exc).__name__}): run just aws-up and just aws-ca"
        if REQUIRED:
            pytest.fail(message)
        pytest.skip(message)
    try:
        yield clients
    finally:
        # Always runs, even when the test failed: every step is attempted on its own.
        cleanup_resources(clients, it_settings)


def test_ensure_creates_table_with_ttl_and_queues_with_redrive_on_the_emulator(aws, it_settings):
    first = ensure_resources(aws, it_settings)
    second = ensure_resources(aws, it_settings)
    assert first == second

    table = aws.dynamodb.describe_table(TableName=it_settings.table)["Table"]
    assert table["TableStatus"] == "ACTIVE"
    assert table["BillingModeSummary"]["BillingMode"] == "PAY_PER_REQUEST"
    # The emulator reports ENABLING at once and ENABLED about 3 s later (measured), so poll with a bound.
    deadline = time.monotonic() + 15
    while True:
        ttl = aws.dynamodb.describe_time_to_live(TableName=it_settings.table)["TimeToLiveDescription"]
        if ttl["TimeToLiveStatus"] == "ENABLED" or time.monotonic() > deadline:
            break
        time.sleep(0.25)
    assert ttl["TimeToLiveStatus"] == "ENABLED"
    assert ttl["AttributeName"] == "ttl"

    dlq_arn = aws.sqs.get_queue_attributes(
        QueueUrl=first.dlq, AttributeNames=["QueueArn"]
    )["Attributes"]["QueueArn"]
    attrs = aws.sqs.get_queue_attributes(QueueUrl=first.queue, AttributeNames=["All"])["Attributes"]
    policy = json.loads(attrs["RedrivePolicy"])
    assert policy["deadLetterTargetArn"] == dlq_arn
    assert int(policy["maxReceiveCount"]) == 3
    assert attrs["VisibilityTimeout"] == "2"


class _Denied:
    """Stands in for an emulator that fails the queue delete on every call."""

    def get_queue_url(self, QueueName):
        return {"QueueUrl": f"https://127.0.0.1:9297/000000000000/{QueueName}"}

    def delete_queue(self, QueueUrl):
        raise ClientError({"Error": {"Code": "AccessDenied", "Message": "no"}}, "DeleteQueue")


class _Table:
    def __init__(self):
        self.deleted: list[str] = []

    def delete_table(self, TableName):
        self.deleted.append(TableName)

    def describe_table(self, TableName):
        raise ClientError({"Error": {"Code": "ResourceNotFoundException", "Message": "gone"}}, "DescribeTable")


def test_cleanup_still_deletes_the_table_when_the_queue_delete_fails(it_settings, caplog):
    table = _Table()
    with caplog.at_level(logging.ERROR, logger="notifications.tests"):
        failures = cleanup_resources(AwsClients(table, _Denied()), it_settings, wait_seconds=0.05)
    assert table.deleted == [it_settings.table]
    assert it_settings.queue_name in " ".join(failures)
    assert "test cleanup step delete queue" in caplog.text
