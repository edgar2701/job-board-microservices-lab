"""The delivery worker: receives the delivery jobs from SQS and simulates the email.

Order per job: send, then mark `emailed_at` (the conditional update), then log `email_sent` only when this call
set the mark, then delete. A failed send leaves the message for redelivery. A crash after the send but before the
mark yields a duplicate email (at-least-once). After 3 receives SQS moves the message to the dead-letter queue."""

import json
import logging
import threading
from collections.abc import Callable
from typing import Any

logger = logging.getLogger("notifications.delivery")
RECEIVE_MAX_MESSAGES = 5
RECEIVE_WAIT_SECONDS = 2
BACKOFF_START_SECONDS = 1.0
BACKOFF_CAP_SECONDS = 30.0
REQUIRED_FIELDS = ("notification_id", "recipient_id", "type")


class DeliveryFailure(RuntimeError):
    pass


def default_send(fields: dict[str, str]) -> None:
    # The simulated email has no content; its email_sent line is logged by the worker once the mark is set.
    return None


class DeliveryWorker:
    def __init__(
        self,
        sqs: Any,
        inbox: Any,
        queue_url: str,
        send: Callable[[dict[str, str]], None] | None = None,
        *,
        fail_for: frozenset[str] = frozenset(),
        stop_event: threading.Event | None = None,
    ):
        self._sqs = sqs
        self._inbox = inbox
        self._queue_url = queue_url
        self._send = send or default_send
        self._fail_for = fail_for
        self._stop = stop_event or threading.Event()
        self._thread: threading.Thread | None = None

    def run_once(self) -> int:
        response = self._sqs.receive_message(
            QueueUrl=self._queue_url, MaxNumberOfMessages=RECEIVE_MAX_MESSAGES, WaitTimeSeconds=RECEIVE_WAIT_SECONDS
        )
        messages = response.get("Messages", [])
        for message in messages:
            try:
                self._deliver(message)
            except Exception as exc:
                logger.warning("delivery of one message failed, it stays queued: %s", type(exc).__name__)
        return len(messages)

    def _deliver(self, message: dict[str, Any]) -> None:
        body = json.loads(message["Body"])
        if not isinstance(body, dict) or any(not isinstance(body.get(name), str) for name in REQUIRED_FIELDS):
            raise ValueError("malformed delivery job")
        fields = {name: body[name] for name in REQUIRED_FIELDS}
        if fields["recipient_id"] in self._fail_for:
            # Injected failure: raised before the conditional update, so nothing is marked.
            raise DeliveryFailure("injected failure for this recipient")
        self._send(fields)
        if self._inbox.mark_emailed(fields["recipient_id"], fields["notification_id"]):
            # Ids only: the log line has no content.
            logger.info(
                "email_sent",
                extra={"notification_id": fields["notification_id"], "recipient_id": fields["recipient_id"], "type": fields["type"]},
            )
        self._sqs.delete_message(QueueUrl=self._queue_url, ReceiptHandle=message["ReceiptHandle"])

    def run(self) -> None:
        backoff = BACKOFF_START_SECONDS
        while not self._stop.is_set():
            try:
                self.run_once()
                backoff = BACKOFF_START_SECONDS
            except Exception as exc:
                logger.warning("delivery cycle failed (%s), retrying in %s s", type(exc).__name__, backoff)
                self._stop.wait(backoff)
                backoff = min(backoff * 2, BACKOFF_CAP_SECONDS)

    def start(self) -> None:
        self._thread = threading.Thread(target=self.run, name="notifications-delivery", daemon=True)
        self._thread.start()

    def stop(self, timeout: float) -> bool:
        self._stop.set()
        if self._thread is None:
            return True
        self._thread.join(timeout)
        return not self._thread.is_alive()

    def alive(self) -> bool:
        return self._thread is not None and self._thread.is_alive()
