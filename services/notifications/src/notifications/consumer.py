"""The Applications consumer: Kafka to inbox, SQS and Valkey, with the failure policy of
docs/service-contract.md section 2. Runs in a daemon thread that owns and closes the Kafka consumer.

Every wait is done by pausing the assignment and polling (so the member is not evicted) until the
deadline or the stop event; a rebalance abandons the in-flight message (everything is idempotent)."""

import json
import logging
import threading
import time
from collections.abc import Callable
from enum import StrEnum
from typing import Any

from confluent_kafka import Consumer, KafkaException, Producer

from notifications.events import (
    Envelope,
    Failure,
    Notification,
    build_state_signal,
    classify,
    error_name,
    parse_envelope,
    to_notification,
)

logger = logging.getLogger("notifications.consumer")
RETRY_DELAYS = (0.2, 1.0, 5.0)
INFRA_START_SECONDS = 1.0
INFRA_CAP_SECONDS = 30.0
POLL_STEP_SECONDS = 0.2
DLQ_FLUSH_SECONDS = 10
CHANNEL_PREFIX = "notifications:user:"
TRACEPARENT = "traceparent"


class Outcome(StrEnum):
    INSERTED = "INSERTED"
    DUPLICATE = "DUPLICATE"
    SKIPPED = "SKIPPED"


class ValkeyPublisher:
    """The live signal: the Notification JSON on notifications:user:<recipient>. Errors are the caller's to swallow."""

    def __init__(self, client: Any):
        self._client = client

    def publish(self, user_id: str, payload: dict[str, Any]) -> None:
        self._client.publish(CHANNEL_PREFIX + user_id, json.dumps(payload, separators=(",", ":")))


def kafka_consumer(settings: Any) -> Consumer:
    return Consumer(
        {
            "bootstrap.servers": settings.kafka_bootstrap,
            "group.id": settings.group_id,
            "enable.auto.commit": False,
            "auto.offset.reset": "earliest",
            "enable.partition.eof": False,
        }
    )


def kafka_producer(settings: Any) -> Producer:
    return Producer({"bootstrap.servers": settings.kafka_bootstrap, "enable.idempotence": True, "acks": "all"})


def _without_nulls(item: dict[str, Any]) -> dict[str, Any]:
    return {name: value for name, value in item.items() if value is not None}


class ApplicationsConsumer:
    def __init__(
        self,
        settings: Any,
        inbox: Any,
        sqs: Any,
        queue_url: str,
        publisher: Any,
        kafka_consumer: Any,
        dlq_producer: Any,
        *,
        stop_event: threading.Event | None = None,
        sleep: Callable[[float], None] | None = None,
    ):
        self._settings = settings
        self._inbox = inbox
        self._sqs = sqs
        self._queue_url = queue_url
        self._publisher = publisher
        self._consumer = kafka_consumer
        self._dlq = dlq_producer
        self._stop = stop_event or threading.Event()
        self._sleep = sleep or self._poll_wait
        self._revoked = False
        self._thread: threading.Thread | None = None

    # One record: effects, then the caller commits.

    def process(self, message: Any) -> Outcome:
        envelope = parse_envelope(message.value(), message.key())
        notification = to_notification(envelope)
        if notification is None:
            return Outcome.SKIPPED
        inserted = self._inbox.put_if_absent(_without_nulls(notification.item()))
        # Dual write: after the put, whether it inserted or found the item, the delivery job and the live signal go out.
        self._sqs.send_message(QueueUrl=self._queue_url, MessageBody=json.dumps(_job(notification), separators=(",", ":")))
        self._publish(notification)
        self._publish_state_signals(envelope)
        return Outcome.INSERTED if inserted else Outcome.DUPLICATE

    def _publish(self, notification: Notification) -> None:
        try:
            self._publisher.publish(notification.recipient_id, notification.payload())
        except Exception as exc:
            logger.warning("live publish failed, clients catch up on reconnect: %s", type(exc).__name__)

    def _publish_state_signals(self, envelope: Envelope) -> None:
        signal = build_state_signal(envelope)
        # Each participant gets its own try: one failed send does not skip the other (T4: logged, never retried).
        for participant in (envelope.candidate_id, envelope.recruiter_id):
            try:
                self._publisher.publish(participant, signal)
            except Exception as exc:
                logger.warning("state signal publish failed: %s", type(exc).__name__)

    # The failure policy.

    def _handle(self, message: Any) -> bool:
        """True when the record is done (processed, or dead-lettered and confirmed) and may be committed."""
        record_failures = 0
        infra_delay = INFRA_START_SECONDS
        while True:
            if self._stop.is_set() or self._revoked:
                return False
            try:
                self.process(message)
                return True
            except Exception as exc:
                kind = classify(exc)
                if kind is Failure.POISON:
                    return self._dead_letter(message, exc, attempts=1)
                if kind is Failure.INFRA:
                    logger.warning("infrastructure failure, retrying in %s s: %s", infra_delay, type(exc).__name__)
                    self._sleep(infra_delay)
                    infra_delay = min(infra_delay * 2, INFRA_CAP_SECONDS)
                    continue
                record_failures += 1
                logger.warning("record failure %d: %s", record_failures, type(exc).__name__)
                if record_failures > len(RETRY_DELAYS):
                    return self._dead_letter(message, exc, attempts=4)
                self._sleep(RETRY_DELAYS[record_failures - 1])

    def _dead_letter(self, message: Any, exc: BaseException, attempts: int) -> bool:
        headers: list[tuple[str, bytes]] = [
            ("x-original-topic", message.topic().encode()),
            ("x-original-partition", str(message.partition()).encode()),
            ("x-original-offset", str(message.offset()).encode()),
            ("x-error", error_name(exc).encode()),
            ("x-attempts", str(attempts).encode()),
        ]
        for name, value in message.headers() or []:
            if name == TRACEPARENT and value is not None:
                headers.append((TRACEPARENT, value))
                break
        logger.warning("dead-lettering a record (x-attempts %d): %s", attempts, error_name(exc))
        return self._publish_confirmed(message.key(), message.value(), headers)

    def _publish_confirmed(self, key: bytes | None, value: bytes | None, headers: list[tuple[str, bytes]]) -> bool:
        """Confirmed only when flush returned 0 AND the delivery callback reported no error."""
        backoff = INFRA_START_SECONDS
        produced = False
        state: dict[str, Any] = {"called": False, "error": None}
        while True:
            if not produced:
                state = {"called": False, "error": None}

                def on_delivery(error: Any, _message: Any, state: dict[str, Any] = state) -> None:
                    state["called"] = True
                    state["error"] = error

                try:
                    self._dlq.produce(
                        self._settings.dlq_topic, key=key, value=value, headers=headers, on_delivery=on_delivery
                    )
                    produced = True
                except BufferError:
                    self._dlq.poll(0.1)
                    if self._stop.is_set():
                        return False
                    continue
                except Exception as exc:
                    # Not confirmed (for example KafkaException: message too large): back off, produce again, never commit.
                    logger.warning("dead-letter produce failed, retrying: %s", type(exc).__name__)
                    if self._stop.is_set():
                        return False
                    self._stop.wait(backoff)
                    backoff = min(backoff * 2, INFRA_CAP_SECONDS)
                    continue
            remaining = self._dlq.flush(DLQ_FLUSH_SECONDS)
            if remaining == 0 and state["called"] and state["error"] is None:
                return True
            if remaining == 0:
                produced = False  # delivered with an error, or never reported: produce again
            logger.warning("dead-letter publish not confirmed, retrying")
            if self._stop.is_set():
                return False
            # stop_event.wait, not _sleep: _poll_wait returns at once after a revoke and this retry would spin.
            self._stop.wait(backoff)
            backoff = min(backoff * 2, INFRA_CAP_SECONDS)

    def _commit(self, message: Any) -> None:
        try:
            self._consumer.commit(message=message, asynchronous=False)
        except KafkaException as exc:
            # Redelivery is safe: every effect is idempotent.
            logger.warning("offset commit failed, the record may be redelivered: %s", type(exc).__name__)

    def _on_revoke(self, _consumer: Any, _partitions: Any) -> None:
        self._revoked = True

    def _poll_wait(self, seconds: float) -> None:
        """Waits by polling with the partitions paused, so poll() is never starved and the member stays."""
        assignment = self._consumer.assignment()
        self._consumer.pause(assignment)
        try:
            deadline = time.monotonic() + seconds
            while not self._stop.is_set() and not self._revoked:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                self._consumer.poll(min(POLL_STEP_SECONDS, remaining))
        finally:
            try:
                self._consumer.resume(assignment)
            except KafkaException as exc:
                logger.warning("resume after a wait failed: %s", type(exc).__name__)

    # The thread.

    def run(self) -> None:
        try:
            self._consumer.subscribe([self._settings.topic], on_revoke=self._on_revoke)
            while not self._stop.is_set():
                try:
                    message = self._consumer.poll(POLL_STEP_SECONDS)
                except KafkaException as exc:
                    logger.warning("poll failed, retrying: %s", type(exc).__name__)
                    self._stop.wait(INFRA_START_SECONDS)
                    continue
                if message is None:
                    continue
                if message.error() is not None:
                    logger.warning("kafka delivered an error record, skipping it")
                    continue
                self._revoked = False
                if self._handle(message):
                    self._commit(message)
        except Exception as exc:
            logger.error("applications consumer stopped: %s", type(exc).__name__)
        finally:
            try:
                self._consumer.close()
            except Exception as exc:
                logger.warning("closing the consumer failed: %s", type(exc).__name__)

    def start(self) -> None:
        self._thread = threading.Thread(target=self.run, name="applications-consumer", daemon=True)
        self._thread.start()

    def stop(self, timeout: float) -> bool:
        self._stop.set()
        if self._thread is None:
            return True
        self._thread.join(timeout)
        return not self._thread.is_alive()

    def alive(self) -> bool:
        return self._thread is not None and self._thread.is_alive()


def _job(notification: Notification) -> dict[str, str]:
    return {
        "notification_id": notification.id,
        "recipient_id": notification.recipient_id,
        "type": notification.type,
        "channel": "email",
    }
