import json

import pytest
from botocore.exceptions import ClientError, EndpointConnectionError

from notifications.aws import AwsClients, AwsUnavailable, ensure_resources, make_clients, table_ready

ACCOUNT = "000000000000"
ENDPOINT = "https://127.0.0.1:9297"


def client_error(code: str, message: str = "boom", status: int = 400) -> ClientError:
    return ClientError(
        {"Error": {"Code": code, "Message": message}, "ResponseMetadata": {"HTTPStatusCode": status}},
        "Op",
    )


class FakeClock:
    def __init__(self):
        self.now = 0.0

    def __call__(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


class FakeDynamo:
    def __init__(self, active_after: int = 0, race_create: bool = False):
        self.tables: dict[str, dict] = {}
        self.create_calls: list[str] = []
        self.active_after = active_after
        self.race_create = race_create
        self.unreachable_calls = 0

    def _maybe_unreachable(self):
        if self.unreachable_calls:
            self.unreachable_calls -= 1
            raise EndpointConnectionError(endpoint_url=ENDPOINT)

    def create_table(self, **kwargs):
        self._maybe_unreachable()
        name = kwargs["TableName"]
        self.create_calls.append(name)
        if self.race_create:
            # A peer created the table between our check and our create.
            self.race_create = False
            self.tables.setdefault(name, self._new(kwargs))
            raise client_error("ResourceInUseException", "Table already exists")
        if name in self.tables:
            raise client_error("ResourceInUseException", "Table already exists")
        self.tables[name] = self._new(kwargs)
        return {"TableDescription": {"TableName": name}}

    def _new(self, kwargs):
        return {"spec": kwargs, "describes": 0, "ttl": "DISABLED", "ttl_updates": 0}

    def describe_table(self, TableName):
        self._maybe_unreachable()
        table = self.tables.get(TableName)
        if table is None:
            raise client_error("ResourceNotFoundException", "not found")
        table["describes"] += 1
        status = "ACTIVE" if table["describes"] > self.active_after else "CREATING"
        return {"Table": {"TableName": TableName, "TableStatus": status}}

    def describe_time_to_live(self, TableName):
        self._maybe_unreachable()
        return {"TimeToLiveDescription": {"TimeToLiveStatus": self.tables[TableName]["ttl"]}}

    def update_time_to_live(self, TableName, TimeToLiveSpecification):
        self._maybe_unreachable()
        table = self.tables[TableName]
        if table["ttl"] != "DISABLED":
            raise client_error("ValidationException", "TimeToLive is already enabled")
        table["ttl"] = "ENABLED"
        table["ttl_updates"] += 1
        table["ttl_spec"] = TimeToLiveSpecification
        return {"TimeToLiveSpecification": TimeToLiveSpecification}


class FakeSqs:
    def __init__(self, race_create: bool = False):
        self.queues: dict[str, dict] = {}
        self.create_calls: list[str] = []
        self.race_create = race_create
        self.unreachable_calls = 0

    def _maybe_unreachable(self):
        if self.unreachable_calls:
            self.unreachable_calls -= 1
            raise EndpointConnectionError(endpoint_url=ENDPOINT)

    def _url(self, name):
        return f"{ENDPOINT}/{ACCOUNT}/{name}"

    def _name_from_url(self, url):
        return url.rsplit("/", 1)[1]

    def get_queue_url(self, QueueName):
        self._maybe_unreachable()
        if QueueName not in self.queues:
            raise client_error("AWS.SimpleQueueService.NonExistentQueue", "missing")
        return {"QueueUrl": self._url(QueueName)}

    def create_queue(self, QueueName, Attributes=None):
        self._maybe_unreachable()
        self.create_calls.append(QueueName)
        if self.race_create:
            self.race_create = False
            self.queues.setdefault(QueueName, self._new(QueueName, Attributes))
            raise client_error("QueueNameExists", "already exists")
        if QueueName in self.queues:
            raise client_error("QueueNameExists", "already exists")
        self.queues[QueueName] = self._new(QueueName, Attributes)
        return {"QueueUrl": self._url(QueueName)}

    def _new(self, name, attributes):
        return {"attributes": dict(attributes or {}), "arn": f"arn:aws:sqs:us-east-1:{ACCOUNT}:{name}"}

    def get_queue_attributes(self, QueueUrl, AttributeNames):
        self._maybe_unreachable()
        queue = self.queues[self._name_from_url(QueueUrl)]
        return {"Attributes": {"QueueArn": queue["arn"]}}


@pytest.fixture
def aws_env(monkeypatch):
    monkeypatch.setenv("AWS_ENDPOINT_URL", ENDPOINT)
    monkeypatch.setenv("AWS_DEFAULT_REGION", "us-east-1")
    monkeypatch.setenv("AWS_REGION", "us-east-1")
    monkeypatch.setenv("AWS_ACCESS_KEY_ID", "test")
    monkeypatch.setenv("AWS_SECRET_ACCESS_KEY", "test")


def test_make_clients_are_low_level_with_the_required_config(aws_env, settings):
    clients = make_clients(settings)
    assert isinstance(clients, AwsClients)
    for client in (clients.dynamodb, clients.sqs):
        config = client.meta.config
        assert config.connect_timeout == 2
        assert config.read_timeout == 5
        assert config.retries == {"mode": "standard", "total_max_attempts": 3}
    assert clients.dynamodb.meta.service_model.service_name == "dynamodb"
    assert clients.sqs.meta.service_model.service_name == "sqs"


def test_ensure_creates_the_table_with_on_demand_billing_typed_keys_and_ttl(settings):
    ddb, sqs = FakeDynamo(), FakeSqs()
    ensure_resources(AwsClients(ddb, sqs), settings, sleep=lambda s: None)
    spec = ddb.tables[settings.table]["spec"]
    assert spec["BillingMode"] == "PAY_PER_REQUEST"
    assert spec["KeySchema"] == [
        {"AttributeName": "pk", "KeyType": "HASH"},
        {"AttributeName": "sk", "KeyType": "RANGE"},
    ]
    assert {"AttributeName": "pk", "AttributeType": "S"} in spec["AttributeDefinitions"]
    assert {"AttributeName": "sk", "AttributeType": "S"} in spec["AttributeDefinitions"]
    assert ddb.tables[settings.table]["ttl"] == "ENABLED"
    assert ddb.tables[settings.table]["ttl_spec"] == {"Enabled": True, "AttributeName": "ttl"}


def test_dead_letter_queue_comes_first_and_redrive_is_a_json_string(settings):
    ddb, sqs = FakeDynamo(), FakeSqs()
    urls = ensure_resources(AwsClients(ddb, sqs), settings, sleep=lambda s: None)
    assert sqs.create_calls == [settings.dlq_queue_name, settings.queue_name]
    main = sqs.queues[settings.queue_name]["attributes"]
    assert isinstance(main["RedrivePolicy"], str)
    policy = json.loads(main["RedrivePolicy"])
    assert policy == {
        "deadLetterTargetArn": sqs.queues[settings.dlq_queue_name]["arn"],
        "maxReceiveCount": 3,
    }
    assert main["VisibilityTimeout"] == "30"
    assert urls.queue.endswith("/" + settings.queue_name)
    assert urls.dlq.endswith("/" + settings.dlq_queue_name)


def test_ensure_is_idempotent_on_existing_resources(settings):
    ddb, sqs = FakeDynamo(), FakeSqs()
    first = ensure_resources(AwsClients(ddb, sqs), settings, sleep=lambda s: None)
    second = ensure_resources(AwsClients(ddb, sqs), settings, sleep=lambda s: None)
    assert first == second
    assert ddb.create_calls == [settings.table, settings.table]
    assert sqs.create_calls == [settings.dlq_queue_name, settings.queue_name]
    assert ddb.tables[settings.table]["ttl_updates"] == 1


def test_ensure_tolerates_already_exists_races(settings):
    ddb = FakeDynamo(race_create=True)
    sqs = FakeSqs(race_create=True)
    urls = ensure_resources(AwsClients(ddb, sqs), settings, sleep=lambda s: None)
    assert urls.queue.endswith("/" + settings.queue_name)
    assert settings.table in ddb.tables


def test_ensure_waits_until_the_table_is_active(settings):
    clock = FakeClock()
    ddb, sqs = FakeDynamo(active_after=2), FakeSqs()
    ensure_resources(AwsClients(ddb, sqs), settings, sleep=clock.sleep, clock=clock)
    assert ddb.tables[settings.table]["describes"] == 3


def test_ensure_retries_while_the_emulator_is_unreachable(settings):
    clock = FakeClock()
    ddb, sqs = FakeDynamo(), FakeSqs()
    ddb.unreachable_calls = 2
    urls = ensure_resources(AwsClients(ddb, sqs), settings, sleep=clock.sleep, clock=clock)
    assert urls.queue.endswith("/" + settings.queue_name)
    assert clock.now > 0


def test_ensure_gives_up_after_the_deadline(settings):
    clock = FakeClock()
    ddb, sqs = FakeDynamo(), FakeSqs()
    ddb.unreachable_calls = 10_000
    with pytest.raises(AwsUnavailable) as exc:
        ensure_resources(AwsClients(ddb, sqs), settings, sleep=clock.sleep, clock=clock, deadline_seconds=30)
    assert clock.now <= 30
    assert "aws-up" in str(exc.value)


def test_table_ready_reports_active_and_missing(settings):
    ddb = FakeDynamo()
    clients = AwsClients(ddb, FakeSqs())
    assert table_ready(clients, settings.table) is False
    ddb.create_table(TableName=settings.table, BillingMode="PAY_PER_REQUEST", KeySchema=[], AttributeDefinitions=[])
    assert table_ready(clients, settings.table) is True
