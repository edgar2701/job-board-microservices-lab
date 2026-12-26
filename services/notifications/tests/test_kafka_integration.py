"""Consumer, DLQ and delivery against the dev broker and the dev AWS emulator.

Unique names only: topics `applications.it.<suffix>` (and their .dlq), group `notifications.it.<suffix>`,
table and queues `test-notif-<suffix>...`. Every one is deleted in the fixture teardown, step by step,
even when the test failed. Skips loudly when a dependency does not answer; fails when the
NOTIFICATIONS_KAFKA_IT_REQUIRED / NOTIFICATIONS_AWS_IT_REQUIRED variables are 1."""

import json
import logging
import os
import threading
import time
import uuid
from datetime import UTC, datetime
from types import SimpleNamespace

import pytest
from botocore.exceptions import ConnectTimeoutError, EndpointConnectionError, SSLError
from confluent_kafka import Consumer, ConsumerGroupTopicPartitions, KafkaError, KafkaException, Producer
from confluent_kafka.admin import AdminClient, NewTopic

from fakes import RecordingPublisher
from notifications.aws import ensure_resources, make_clients
from notifications.consumer import ApplicationsConsumer, kafka_consumer, kafka_producer
from notifications.delivery import DeliveryWorker
from notifications.inbox import InboxStore, make_notification_id
from test_aws_integration import cleanup_resources

pytestmark = pytest.mark.integration

LOG = logging.getLogger("notifications.tests")
KAFKA_REQUIRED = os.environ.get("NOTIFICATIONS_KAFKA_IT_REQUIRED") == "1"
AWS_REQUIRED = os.environ.get("NOTIFICATIONS_AWS_IT_REQUIRED") == "1"
TRACE = "0af7651916cd43dd8448eb211c80319c"
TRACEPARENT = b"00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"
JOB = "b0000000-0000-4000-8000-000000000002"
# One day old: an inbox item expires 30 days after this time, and the emulator deletes an expired item at once.
OCCURRED = datetime.fromtimestamp(time.time() - 86400, UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")
PROCESSED_HEADERS = {"x-original-topic", "x-original-partition", "x-original-offset", "x-error", "x-attempts"}


def _missing(message: str) -> None:
    if KAFKA_REQUIRED or AWS_REQUIRED:
        pytest.fail(message)
    pytest.skip(message)


def envelope(event: str, app: str, recruiter: str, candidate: str, *, status: str = "submitted") -> bytes:
    return json.dumps(
        {
            "id": event,
            "type": "application.submitted",
            "version": 1,
            "occurred_at": OCCURRED,
            "trace_id": TRACE,
            "data": {
                "id": app,
                "job_id": JOB,
                "candidate_id": candidate,
                "recruiter_id": recruiter,
                "status": status,
                "created_at": OCCURRED,
                "updated_at": OCCURRED,
            },
        }
    ).encode()


def wait_until(predicate, what: str, seconds: float = 40.0):
    deadline = time.monotonic() + seconds
    while True:
        value = predicate()
        if value:
            return value
        if time.monotonic() > deadline:
            raise AssertionError(f"timed out after {seconds:.0f} s waiting for {what}")
        time.sleep(0.25)


def produce(settings, topic: str, key: bytes, value: bytes, headers=None) -> None:
    producer = Producer({"bootstrap.servers": settings.kafka_bootstrap, "acks": "all", "enable.idempotence": True})
    results: list = []
    producer.produce(topic, key=key, value=value, headers=headers, on_delivery=lambda err, _msg: results.append(err))
    assert producer.flush(10) == 0
    assert results == [None]


def committed_offset(admin, group: str, topic: str) -> int:
    future = admin.list_consumer_group_offsets([ConsumerGroupTopicPartitions(group, [_tp(topic)])])[group]
    return future.result().topic_partitions[0].offset


def _tp(topic: str):
    from confluent_kafka import TopicPartition

    return TopicPartition(topic, 0)


def read_dlq(settings, reader_group: str, count: int, seconds: float = 40.0) -> list:
    reader = Consumer(
        {
            "bootstrap.servers": settings.kafka_bootstrap,
            "group.id": reader_group,
            "auto.offset.reset": "earliest",
            "enable.auto.commit": False,
        }
    )
    reader.subscribe([settings.dlq_topic])
    records: list = []
    deadline = time.monotonic() + seconds
    try:
        while len(records) < count and time.monotonic() < deadline:
            message = reader.poll(0.5)
            if message is not None and message.error() is None:
                records.append(message)
    finally:
        reader.close()
    return records


@pytest.fixture
def stack(make_settings):
    bootstrap = os.environ.get("KAFKA_BOOTSTRAP_SERVERS")
    if not bootstrap:
        _missing("KAFKA_BOOTSTRAP_SERVERS is not set (run just notifications-test, which reads .env.host)")
    if not os.environ.get("AWS_ENDPOINT_URL"):
        _missing("AWS_ENDPOINT_URL is not set (run just notifications-test, which reads .env.host)")
    admin = AdminClient({"bootstrap.servers": bootstrap})
    try:
        admin.list_topics(timeout=5)
    except Exception as exc:
        _missing(f"Kafka does not answer ({type(exc).__name__}): run just up")

    suffix = uuid.uuid4().hex[:10]
    settings = make_settings(
        kafka_bootstrap=bootstrap,
        topic=f"applications.it.{suffix}",
        group_id=f"notifications.it.{suffix}",
        table=f"test-notif-{suffix}",
        queue_name=f"test-notif-{suffix}-send",
        dlq_queue_name=f"test-notif-{suffix}-send-dlq",
        queue_visibility=2,
    )
    clients = make_clients(settings)
    try:
        clients.dynamodb.list_tables(Limit=1)
    except (EndpointConnectionError, ConnectTimeoutError, SSLError) as exc:
        _missing(f"AWS emulator does not answer ({type(exc).__name__}): run just aws-up and just aws-ca")

    state = SimpleNamespace(
        settings=settings,
        clients=clients,
        admin=admin,
        bootstrap=bootstrap,
        consumer=None,
        worker=None,
        stop=threading.Event(),
        publisher=RecordingPublisher(),
        sent=[],
        reader=f"notifications.it.{suffix}.dlqreader",
        groups=[f"notifications.it.{suffix}", f"notifications.it.{suffix}.dlqreader"],
    )
    # Everything below is inside try: the cleanup in finally runs even when creating the resources failed.
    try:
        futures = admin.create_topics(
            [NewTopic(settings.topic, num_partitions=1, replication_factor=1), NewTopic(settings.dlq_topic, num_partitions=1, replication_factor=1)]
        )
        for future in futures.values():
            future.result(timeout=20)
        state.urls = ensure_resources(clients, settings)
        state.inbox = InboxStore(clients.dynamodb, settings.table)
        yield state
    finally:
        failures = _cleanup(state)
        assert not failures, f"test cleanup steps failed: {failures}"


def _cleanup(state) -> list[str]:
    failures: list[str] = []

    def step(name, action):
        try:
            action()
        except Exception as exc:
            failures.append(name)
            LOG.error("kafka test cleanup step %s failed: %s", name, type(exc).__name__)

    def stop_threads():
        state.stop.set()
        if state.consumer is not None:
            assert state.consumer.stop(10), "consumer thread did not stop"
        if state.worker is not None:
            assert state.worker.stop(10), "worker thread did not stop"

    def delete_topics():
        for future in state.admin.delete_topics([state.settings.topic, state.settings.dlq_topic]).values():
            future.result(timeout=20)

    def delete_groups():
        for future in state.admin.delete_consumer_groups(state.groups).values():
            try:
                future.result(timeout=20)
            except KafkaException as exc:
                # A group that never joined (the DLQ reader in most tests) does not exist: that is fine.
                if exc.args[0].code() != KafkaError.GROUP_ID_NOT_FOUND:
                    raise

    step("stop threads", stop_threads)
    step("delete topics", delete_topics)
    step("delete consumer groups", delete_groups)
    for name in cleanup_resources(state.clients, state.settings):
        failures.append(name)
    return failures


def start_consumer(state) -> ApplicationsConsumer:
    state.consumer = ApplicationsConsumer(
        state.settings,
        state.inbox,
        state.clients.sqs,
        state.urls.queue,
        state.publisher,
        kafka_consumer(state.settings),
        kafka_producer(state.settings),
        stop_event=state.stop,
    )
    state.consumer.start()
    return state.consumer


def start_worker(state, fail_for=frozenset()) -> DeliveryWorker:
    state.worker = DeliveryWorker(
        state.clients.sqs,
        state.inbox,
        state.urls.queue,
        send=state.sent.append,
        fail_for=fail_for,
        stop_event=state.stop,
    )
    state.worker.start()
    return state.worker


def item_for(state, recipient: str, event: str):
    notification = make_notification_id(OCCURRED, event)
    return state.inbox.query_page(recipient, 10, None)[0], notification


def wait_item(state, recipient: str, event: str) -> dict:
    """Waits for the inbox item of this event and returns it."""
    notification = make_notification_id(OCCURRED, event)
    found = wait_until(lambda: [i for i in state.inbox.query_page(recipient, 10, None)[0] if i["sk"] == f"N#{notification}"], "the inbox item")
    return found[0]


def test_an_application_submitted_reaches_the_inbox_is_delivered_once_and_marked_emailed(stack):
    event, app, recruiter, candidate = (str(uuid.uuid4()) for _ in range(4))
    produce(stack.settings, stack.settings.topic, app.encode(), envelope(event, app, recruiter, candidate))
    start_consumer(stack)
    start_worker(stack)

    item = wait_item(stack, recruiter, event)
    wait_until(lambda: len(stack.sent) == 1, "one delivery")
    wait_until(lambda: wait_item(stack, recruiter, event).get("emailed_at"), "emailed_at")
    assert item["type"] == "application.submitted"
    assert stack.sent[0]["notification_id"] == make_notification_id(OCCURRED, event)
    # The notification goes to the recruiter first; then one state signal to each participant, in no fixed order.
    wait_until(lambda: len(stack.publisher.published) == 3, "three publishes")
    (first_user, first), *signals = stack.publisher.published
    assert first_user == recruiter and first["type"] == "application.submitted"
    assert sorted(user for user, _ in signals) == sorted([recruiter, candidate])
    assert all(body["kind"] == "state" and body["application_id"] == app for _, body in signals)


def test_a_duplicate_record_changes_nothing_in_the_inbox(stack):
    event, app, recruiter, candidate = (str(uuid.uuid4()) for _ in range(4))
    record = envelope(event, app, recruiter, candidate)
    produce(stack.settings, stack.settings.topic, app.encode(), record)
    produce(stack.settings, stack.settings.topic, app.encode(), record)
    start_consumer(stack)
    wait_until(lambda: committed_offset(stack.admin, stack.settings.group_id, stack.settings.topic) == 2, "both records committed")
    items, notification = item_for(stack, recruiter, event)
    assert [item["sk"] for item in items] == [f"N#{notification}"]


def test_junk_bytes_land_byte_exact_in_the_dlq_with_the_exact_headers_and_then_the_offset_advances(stack):
    junk = b"\xff\xfe not an envelope"
    produce(stack.settings, stack.settings.topic, b"junk-key", junk)
    start_consumer(stack)
    wait_until(lambda: committed_offset(stack.admin, stack.settings.group_id, stack.settings.topic) == 1, "the junk record committed")
    (record,) = read_dlq(stack.settings, stack.reader, 1)
    assert record.value() == junk
    assert record.key() == b"junk-key"
    headers = dict(record.headers())
    assert {name for name, _ in record.headers()} == PROCESSED_HEADERS
    assert headers["x-original-topic"] == stack.settings.topic.encode()
    assert headers["x-original-partition"] == b"0"
    assert headers["x-original-offset"] == b"0"
    assert headers["x-error"] == b"UnicodeDecodeError"
    assert headers["x-attempts"] == b"1"


def test_the_real_producer_path_keeps_exactly_one_traceparent_on_the_dlq_record(stack):
    produce(stack.settings, stack.settings.topic, b"tp-key", b"{not json", headers=[("traceparent", TRACEPARENT)])
    start_consumer(stack)
    wait_until(lambda: committed_offset(stack.admin, stack.settings.group_id, stack.settings.topic) == 1, "the junk record committed")
    (record,) = read_dlq(stack.settings, stack.reader, 1)
    traceparents = [value for name, value in record.headers() if name == "traceparent"]
    assert traceparents == [TRACEPARENT]


def test_a_delivery_that_keeps_failing_lands_in_the_dlq_queue_after_the_fourth_receive(stack):
    event, app, recruiter, candidate = (str(uuid.uuid4()) for _ in range(4))
    produce(stack.settings, stack.settings.topic, app.encode(), envelope(event, app, recruiter, candidate))
    start_consumer(stack)
    wait_item(stack, recruiter, event)
    start_worker(stack, fail_for=frozenset({recruiter}))

    def dead_letter():
        response = stack.clients.sqs.receive_message(QueueUrl=stack.urls.dlq, MaxNumberOfMessages=1, WaitTimeSeconds=1)
        return response.get("Messages", [None])[0]

    message = wait_until(dead_letter, "the dead-letter queue", seconds=90)
    body = json.loads(message["Body"])
    assert body["notification_id"] == make_notification_id(OCCURRED, event)
    assert stack.sent == []


def test_the_dlq_record_keeps_exactly_one_traceparent_with_the_kafka_instrumentation_active(stack):
    # The agent's confluent-kafka instrumentation may add its own traceparent on produce: it must not
    # change what the DLQ record carries. The input is produced BEFORE instrumenting (a plain client).
    from opentelemetry.instrumentation.confluent_kafka import ConfluentKafkaInstrumentor

    produce(stack.settings, stack.settings.topic, b"tp-agent-key", b"{not json", headers=[("traceparent", TRACEPARENT)])
    instrumentor = ConfluentKafkaInstrumentor()
    instrumentor.instrument()
    try:
        assert instrumentor.is_instrumented_by_opentelemetry
        start_consumer(stack)
        wait_until(lambda: committed_offset(stack.admin, stack.settings.group_id, stack.settings.topic) == 1, "the junk record committed")
        (record,) = read_dlq(stack.settings, stack.reader, 1)
        traceparents = [value for name, value in record.headers() if name == "traceparent"]
        assert traceparents == [TRACEPARENT]
    finally:
        instrumentor.uninstrument()
