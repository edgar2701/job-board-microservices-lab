"""ApplicationsConsumer: process() with fakes, and the run() policy (DLQ, retries, backoff, commit)."""

import logging
import threading
from collections.abc import Callable

import pytest
from botocore.exceptions import ClientError, EndpointConnectionError
from confluent_kafka import KafkaException

from fakes import (
    FakeDynamo,
    FakeKafkaConsumer,
    FakeMessage,
    FakeProducer,
    FakeSqs,
    RecordingPublisher,
    client_error,
)
from notifications.consumer import ApplicationsConsumer, Outcome
from notifications.inbox import InboxStore

EVENT = "3f2b1c4e-5d6a-4b7c-8d9e-0f1a2b3c4d5e"
APP = "a0000000-0000-4000-8000-000000000001"
JOB = "b0000000-0000-4000-8000-000000000002"
CAND = "c0000000-0000-4000-8000-000000000003"
REC = "d0000000-0000-4000-8000-000000000004"
TRACEPARENT = b"00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"
QUEUE = "https://127.0.0.1:9297/000000000000/test-notif-x-send"


def submitted_bytes(event=EVENT, app=APP) -> bytes:
    import json

    return json.dumps(
        {
            "id": event,
            "type": "application.submitted",
            "version": 1,
            "occurred_at": "2026-11-25T14:03:09.123Z",
            "trace_id": "0af7651916cd43dd8448eb211c80319c",
            "data": {
                "id": app,
                "job_id": JOB,
                "candidate_id": CAND,
                "recruiter_id": REC,
                "status": "submitted",
                "created_at": "2026-11-25T14:03:09.100Z",
                "updated_at": "2026-11-25T14:03:09.100Z",
            },
        }
    ).encode()


def withdrawn_bytes(event=EVENT, app=APP) -> bytes:
    import json

    return json.dumps(
        {
            "id": event,
            "type": "application.withdrawn",
            "version": 1,
            "occurred_at": "2026-11-25T14:03:09.123Z",
            "trace_id": "0af7651916cd43dd8448eb211c80319c",
            "data": {
                "id": app,
                "job_id": JOB,
                "candidate_id": CAND,
                "recruiter_id": REC,
                "status": "withdrawn",
                "created_at": "2026-11-25T14:03:09.100Z",
                "updated_at": "2026-11-25T14:03:09.100Z",
            },
        }
    ).encode()


class FailingInbox:
    """Raises the given errors in order from put_if_absent, then delegates to a real InboxStore."""

    def __init__(self, inner, errors):
        self.inner = inner
        self.errors = list(errors)
        self.calls = 0

    def put_if_absent(self, item):
        self.calls += 1
        if self.errors:
            raise self.errors.pop(0)
        return self.inner.put_if_absent(item)


@pytest.fixture
def ddb():
    return FakeDynamo()


@pytest.fixture
def inbox(ddb):
    return InboxStore(ddb, "t")


@pytest.fixture
def sqs():
    return FakeSqs()


@pytest.fixture
def publisher():
    return RecordingPublisher()


def make_consumer(
    settings,
    inbox,
    sqs,
    publisher,
    *,
    messages=(),
    producer=None,
    kafka=None,
    sleep=None,
    stop=None,
):
    stop_event = stop or threading.Event()
    if kafka is None:
        kafka = FakeKafkaConsumer(messages, on_empty=stop_event.set)
    elif kafka.on_empty is None:
        kafka.on_empty = stop_event.set  # an empty queue ends run() in every test
    producer = producer or FakeProducer()
    sleeps: list[float] = []
    consumer = ApplicationsConsumer(
        settings,
        inbox,
        sqs,
        QUEUE,
        publisher,
        kafka,
        producer,
        stop_event=stop_event,
        sleep=sleep or sleeps.append,
    )
    consumer.sleeps = sleeps
    consumer.kafka = kafka
    consumer.producer = producer
    consumer.stop_event = stop_event
    return consumer


# process(): the dual write and the item

def test_a_new_event_is_stored_enqueued_and_published_once(settings, inbox, ddb, sqs, publisher):
    consumer = make_consumer(settings, inbox, sqs, publisher)
    outcome = consumer.process(FakeMessage(submitted_bytes()))
    assert outcome is Outcome.INSERTED
    assert len(ddb.items) == 1
    assert len(sqs.sent) == 1
    assert len(publisher.published) == 3
    user, payload = publisher.published[0]
    assert user == REC
    assert payload["actor_name"] is None and payload["read_at"] is None and payload["emailed_at"] is None
    assert set(payload) == {"id", "type", "recipient_id", "actor_id", "actor_name", "application_id", "job_id", "created_at", "read_at", "emailed_at"}


def test_the_stored_item_has_no_null_attributes(settings, inbox, ddb, sqs, publisher):
    consumer = make_consumer(settings, inbox, sqs, publisher)
    consumer.process(FakeMessage(submitted_bytes()))
    (stored,) = ddb.items.values()
    assert None not in stored.values()
    assert "read_at" not in stored and "emailed_at" not in stored
    assert all(set(value) in ({"S"}, {"N"}) for value in stored.values())
    # The item without read_at and emailed_at is still updatable by the conditional if_not_exists updates.
    (key,) = ddb.items.keys()
    assert inbox.mark_emailed(key[0][len("USER#"):], key[1][len("N#"):]) is True


def test_the_same_event_twice_stores_one_item_and_still_enqueues_and_publishes(settings, inbox, ddb, sqs, publisher):
    consumer = make_consumer(settings, inbox, sqs, publisher)
    assert consumer.process(FakeMessage(submitted_bytes())) is Outcome.INSERTED
    assert consumer.process(FakeMessage(submitted_bytes())) is Outcome.DUPLICATE
    assert len(ddb.items) == 1
    assert len(sqs.sent) == 2
    assert len(publisher.published) == 6


def test_a_crash_after_the_put_is_repaired_by_the_redelivery(settings, inbox, ddb, sqs, publisher):
    consumer = make_consumer(settings, inbox, sqs, publisher)
    sqs.fail_send = 1
    with pytest.raises(ClientError):
        consumer.process(FakeMessage(submitted_bytes()))
    assert len(ddb.items) == 1 and sqs.sent == []
    assert consumer.process(FakeMessage(submitted_bytes())) is Outcome.DUPLICATE
    assert len(ddb.items) == 1
    assert len(sqs.sent) == 1


def test_a_valkey_publish_failure_does_not_fail_the_processing(settings, inbox, sqs):
    consumer = make_consumer(settings, inbox, sqs, RecordingPublisher(fail=True))
    assert consumer.process(FakeMessage(submitted_bytes())) is Outcome.INSERTED
    assert len(sqs.sent) == 1


def test_a_throttled_put_is_raised_as_is_for_the_policy_to_classify(settings, sqs, publisher):
    class Throttled:
        def put_if_absent(self, item):
            raise client_error("ProvisionedThroughputExceededException", "slow")

    consumer = make_consumer(settings, Throttled(), sqs, publisher)
    with pytest.raises(ClientError):
        consumer.process(FakeMessage(submitted_bytes()))
    assert sqs.sent == []


def test_a_skipped_type_has_no_effect(settings, inbox, ddb, sqs, publisher):
    import json

    body = json.loads(submitted_bytes())
    body["type"] = "application.unknown"
    consumer = make_consumer(settings, inbox, sqs, publisher)
    assert consumer.process(FakeMessage(json.dumps(body).encode())) is Outcome.SKIPPED
    assert ddb.items == {} and sqs.sent == [] and publisher.published == []


def test_a_status_change_signals_both_participants_without_storing_the_signal(settings, inbox, ddb, sqs, publisher):
    consumer = make_consumer(settings, inbox, sqs, publisher)
    outcome = consumer.process(FakeMessage(submitted_bytes()))
    assert outcome is Outcome.INSERTED
    assert len(ddb.items) == 1
    assert len(sqs.sent) == 1
    assert len(publisher.published) == 3
    # [0] is the notification email to the recruiter; [1] and [2] are the state signals.
    assert publisher.published[1][0] == CAND
    assert publisher.published[2][0] == REC
    assert publisher.published[1][1]["kind"] == "state"
    assert publisher.published[2][1]["kind"] == "state"


def test_a_withdrawal_stores_the_recruiter_notification_and_signals_both(settings, inbox, ddb, sqs, publisher):
    consumer = make_consumer(settings, inbox, sqs, publisher)
    outcome = consumer.process(FakeMessage(withdrawn_bytes()))
    assert outcome is Outcome.INSERTED
    assert len(ddb.items) == 1
    assert len(publisher.published) == 3
    # [0] notification to the recruiter, [1] state signal to the candidate, [2] state signal to the recruiter.
    assert publisher.published[1][0] == CAND
    assert publisher.published[2][0] == REC
    assert {p[0] for p in publisher.published} == {CAND, REC}


def test_a_duplicate_event_signals_again_but_stores_nothing_new(settings, inbox, ddb, sqs, publisher):
    consumer = make_consumer(settings, inbox, sqs, publisher)
    assert consumer.process(FakeMessage(submitted_bytes())) is Outcome.INSERTED
    assert consumer.process(FakeMessage(submitted_bytes())) is Outcome.DUPLICATE
    assert len(ddb.items) == 1
    assert len(publisher.published) == 6


class StateSignalFailingPublisher:
    """Fails only the state signal to the candidate; every other send works. Records every attempt."""

    def __init__(self):
        self.attempts: list[tuple[str, str | None]] = []
        self.published: list[tuple[str, dict]] = []

    def publish(self, user_id, payload):
        self.attempts.append((user_id, payload.get("kind")))
        if payload.get("kind") == "state" and user_id == CAND:
            raise RuntimeError("valkey down")
        self.published.append((user_id, payload))


def test_a_failed_state_publish_is_logged_and_not_retried(settings, inbox, ddb, sqs, caplog):
    publisher = StateSignalFailingPublisher()
    consumer = make_consumer(settings, inbox, sqs, publisher)
    with caplog.at_level(logging.WARNING, logger="notifications.consumer"):
        assert consumer.process(FakeMessage(submitted_bytes())) is Outcome.INSERTED
    # The message is processed once: no second SQS job, and the candidate's signal is not sent again.
    assert len(sqs.sent) == 1
    assert publisher.attempts.count((CAND, "state")) == 1
    # The other participant's signal is still sent: one failed send does not skip the next one (T4).
    assert (REC, "state") in publisher.attempts
    assert any("state signal publish failed" in record.getMessage() for record in caplog.records)


# run(): the failure policy

def dlq_headers(record) -> dict[str, bytes]:
    return dict(record["headers"])


def test_poison_goes_to_the_dlq_at_once_with_the_exact_headers(settings, inbox, sqs, publisher):
    message = FakeMessage(b"\xff not utf-8", key=APP.encode(), topic="applications.events", partition=2, offset=17)
    consumer = make_consumer(settings, inbox, sqs, publisher, messages=[message])
    consumer.run()
    (record,) = consumer.producer.produced
    assert record["topic"] == "applications.events.dlq"
    assert record["key"] == APP.encode()
    assert record["value"] == b"\xff not utf-8"
    assert dlq_headers(record) == {
        "x-original-topic": b"applications.events",
        "x-original-partition": b"2",
        "x-original-offset": b"17",
        "x-error": b"UnicodeDecodeError",
        "x-attempts": b"1",
    }
    assert [name for name, _ in record["headers"]] == [
        "x-original-topic",
        "x-original-partition",
        "x-original-offset",
        "x-error",
        "x-attempts",
    ]
    assert consumer.kafka.commits == [17]
    assert consumer.sleeps == []


def test_the_original_traceparent_is_copied_unchanged_and_only_once(settings, inbox, sqs, publisher):
    headers = [("traceparent", TRACEPARENT), ("kafka_dlt-exception-message", b"secret")]
    message = FakeMessage(b"{", key=APP.encode(), headers=headers)
    consumer = make_consumer(settings, inbox, sqs, publisher, messages=[message])
    consumer.run()
    (record,) = consumer.producer.produced
    names = [name for name, _ in record["headers"]]
    assert names.count("traceparent") == 1
    assert dlq_headers(record)["traceparent"] == TRACEPARENT
    assert "kafka_dlt-exception-message" not in names
    assert len(names) == 6


def test_a_record_failure_is_retried_three_times_then_dead_lettered_with_attempts_4(settings, sqs, publisher):
    class Broken:
        def __init__(self):
            self.calls = 0

        def put_if_absent(self, item):
            self.calls += 1
            raise RuntimeError("boom")

    broken = Broken()
    consumer = make_consumer(settings, broken, sqs, publisher, messages=[FakeMessage(submitted_bytes(), offset=4)])
    consumer.run()
    assert broken.calls == 4
    assert consumer.sleeps == [0.2, 1.0, 5.0]
    (record,) = consumer.producer.produced
    assert dlq_headers(record)["x-attempts"] == b"4"
    assert dlq_headers(record)["x-error"] == b"RuntimeError"
    assert consumer.kafka.commits == [4]


def test_a_record_failure_that_recovers_is_committed_without_a_dlq_record(settings, sqs, publisher, inbox, ddb):
    flaky = FailingInbox(inbox, [RuntimeError("once")])
    consumer = make_consumer(settings, flaky, sqs, publisher, messages=[FakeMessage(submitted_bytes(), offset=9)])
    consumer.run()
    assert consumer.sleeps == [0.2]
    assert consumer.producer.produced == []
    assert consumer.kafka.commits == [9]
    assert len(ddb.items) == 1


def test_infrastructure_failures_never_reach_the_dlq_and_back_off_to_the_cap(settings, sqs, publisher, inbox):
    outages = [EndpointConnectionError(endpoint_url="https://127.0.0.1:9297") for _ in range(8)]
    flaky = FailingInbox(inbox, outages)
    consumer = make_consumer(settings, flaky, sqs, publisher, messages=[FakeMessage(submitted_bytes(), offset=3)])
    consumer.run()
    assert consumer.sleeps == [1, 2, 4, 8, 16, 30, 30, 30]
    assert consumer.producer.produced == []
    assert consumer.kafka.commits == [3]


def test_a_throttled_infrastructure_error_is_retried_not_dead_lettered(settings, sqs, publisher, inbox):
    flaky = FailingInbox(inbox, [client_error("ThrottlingException", "slow")])
    consumer = make_consumer(settings, flaky, sqs, publisher, messages=[FakeMessage(submitted_bytes(), offset=5)])
    consumer.run()
    assert consumer.sleeps == [1]
    assert consumer.producer.produced == []
    assert consumer.kafka.commits == [5]


def test_the_commit_waits_for_the_dlq_flush_to_confirm(settings, inbox, sqs, publisher):
    events: list[str] = []
    producer = FakeProducer(flush_results=[1, 0], events=events)
    kafka = FakeKafkaConsumer([FakeMessage(b"{", key=APP.encode(), offset=8)], events=events)
    consumer = make_consumer(settings, inbox, sqs, publisher, producer=producer, kafka=kafka)
    consumer.run()
    assert events.index("flush 1") < events.index("flush 0") < events.index("commit 8")
    assert kafka.commits == [8]


def test_an_undelivered_dlq_record_is_produced_again_and_the_partition_stays_blocked(settings, inbox, sqs, publisher):
    producer = FakeProducer(delivery_errors=[RuntimeError("broker says no"), None])
    consumer = make_consumer(settings, inbox, sqs, publisher, producer=producer, messages=[FakeMessage(b"{", key=APP.encode(), offset=2)])
    consumer.run()
    assert len(producer.produced) == 2
    assert consumer.kafka.commits == [2]


def test_a_full_local_producer_queue_is_handled_and_the_record_still_lands(settings, inbox, sqs, publisher):
    producer = FakeProducer(buffer_errors=2)
    consumer = make_consumer(settings, inbox, sqs, publisher, producer=producer, messages=[FakeMessage(b"{", key=APP.encode(), offset=6)])
    consumer.run()
    assert len(producer.produced) == 1
    assert consumer.kafka.commits == [6]


class RecordingStop(threading.Event):
    """A stop event that records every wait (and returns at once, so the tests never really sleep)."""

    def __init__(self):
        super().__init__()
        self.waits: list[float | None] = []
        self.on_wait: Callable[[], None] | None = None

    def wait(self, timeout=None):
        self.waits.append(timeout)
        if self.on_wait is not None:
            self.on_wait()
        return super().wait(0)


def test_a_dlq_produce_error_is_retried_without_killing_the_thread_or_committing_early(settings, inbox, sqs, publisher, caplog):
    events: list[str] = []
    producer = FakeProducer(
        events=events,
        produce_errors=[KafkaException("message too large"), KafkaException("message too large")],
    )
    kafka = FakeKafkaConsumer(
        [FakeMessage(b"{", key=APP.encode(), offset=21), FakeMessage(submitted_bytes(), offset=22)],
        events=events,
    )
    stop = RecordingStop()
    consumer = make_consumer(settings, inbox, sqs, publisher, producer=producer, kafka=kafka, stop=stop)
    consumer.run()
    assert "applications consumer stopped" not in caplog.text
    assert len(producer.produced) == 1
    assert stop.waits == [1.0, 2.0]  # the backoff, doubling, between the failed produces
    assert events == ["flush 0", "commit 21", "commit 22"]  # nothing committed before the confirmed publish
    assert kafka.closed


def test_a_revoke_during_a_dlq_retry_still_waits_the_backoff(settings, inbox, sqs, publisher):
    kafka = FakeKafkaConsumer([FakeMessage(b"{", key=APP.encode(), offset=23)])
    producer = FakeProducer(produce_errors=[KafkaException("message too large")])
    stop = RecordingStop()
    stop.on_wait = lambda: kafka.on_revoke(kafka, ["tp-0"])
    consumer = make_consumer(settings, inbox, sqs, publisher, producer=producer, kafka=kafka, stop=stop)
    consumer.run()
    assert stop.waits == [1.0]
    assert len(producer.produced) == 1
    assert kafka.commits == [23]


def test_a_commit_error_is_logged_and_the_loop_continues(settings, inbox, sqs, publisher, ddb):
    kafka = FakeKafkaConsumer(
        [FakeMessage(submitted_bytes(), offset=10), FakeMessage(submitted_bytes(event="4a3c2d5f-6e7b-4c8d-9f0a-1b2c3d4e5f60"), offset=11)]
    )
    kafka.commit_errors = [KafkaException("commit failed")]
    consumer = make_consumer(settings, inbox, sqs, publisher, kafka=kafka)
    consumer.run()
    assert kafka.commits == [11]
    assert len(ddb.items) == 2
    assert kafka.closed


def test_a_rebalance_abandons_the_in_flight_message_without_a_commit(settings, sqs, publisher, inbox):
    outages = [EndpointConnectionError(endpoint_url="https://127.0.0.1:9297")]
    flaky = FailingInbox(inbox, outages)
    kafka = FakeKafkaConsumer([FakeMessage(submitted_bytes(), offset=12)])

    def revoke_during_the_wait(seconds):
        kafka.on_revoke(kafka, ["tp-0"])

    consumer = make_consumer(settings, flaky, sqs, publisher, kafka=kafka, sleep=revoke_during_the_wait)
    consumer.run()
    assert flaky.calls == 1
    assert kafka.commits == []
    assert consumer.producer.produced == []


def test_run_subscribes_to_the_topic_and_closes_the_consumer(settings, inbox, sqs, publisher):
    consumer = make_consumer(settings, inbox, sqs, publisher)
    consumer.run()
    assert consumer.kafka.subscribed == ["applications.events"]
    assert consumer.kafka.closed


# start / stop / alive

def test_the_thread_is_a_daemon_that_stops_and_closes_its_consumer(settings, inbox, sqs, publisher):
    kafka = FakeKafkaConsumer()
    stop_event = threading.Event()

    def idle():
        import time

        time.sleep(0.01)

    kafka.poll = lambda timeout=None: (idle(), None)[1]
    consumer = make_consumer(settings, inbox, sqs, publisher, kafka=kafka, stop=stop_event)
    consumer.start()
    assert consumer.alive()
    stop_event.set()
    assert consumer.stop(5) is True
    assert not consumer.alive()
    assert kafka.closed
    assert consumer._thread.daemon is True
