"""DeliveryWorker: one email per notification, idempotent, failure injection and no loss on errors."""

import json
import logging
import threading

import pytest
from botocore.exceptions import EndpointConnectionError

from fakes import FakeDynamo, FakeSqs
from notifications.delivery import DeliveryWorker
from notifications.inbox import InboxStore, make_notification_id

QUEUE = "https://127.0.0.1:9297/000000000000/test-notif-x-send"
EVENT = "3f2b1c4e-5d6a-4b7c-8d9e-0f1a2b3c4d5e"
REC = "d0000000-0000-4000-8000-000000000004"
CAND = "c0000000-0000-4000-8000-000000000003"
OCCURRED = "2026-11-25T14:03:09.123Z"
NOTIFICATION = make_notification_id(OCCURRED, EVENT)


def stored_item():
    return {
        "pk": f"USER#{REC}",
        "sk": f"N#{NOTIFICATION}",
        "event_id": EVENT,
        "type": "application.submitted",
        "recipient_id": REC,
        "actor_id": CAND,
        "application_id": "a0000000-0000-4000-8000-000000000001",
        "job_id": "b0000000-0000-4000-8000-000000000002",
        "created_at": OCCURRED,
        "ttl": 1893456000,
    }


def job_body(recipient=REC):
    return json.dumps(
        {"notification_id": NOTIFICATION, "recipient_id": recipient, "type": "application.submitted", "channel": "email"}
    )


@pytest.fixture
def ddb():
    dynamo = FakeDynamo()
    dynamo.put_item(TableName="t", Item={"pk": {"S": f"USER#{REC}"}, "sk": {"S": f"N#{NOTIFICATION}"}, "type": {"S": "application.submitted"}, "recipient_id": {"S": REC}, "actor_id": {"S": CAND}, "application_id": {"S": "a0000000-0000-4000-8000-000000000001"}, "job_id": {"S": "b0000000-0000-4000-8000-000000000002"}, "created_at": {"S": OCCURRED}})
    return dynamo


@pytest.fixture
def inbox(ddb):
    return InboxStore(ddb, "t")


def emailed(ddb):
    return ddb.items[(f"USER#{REC}", f"N#{NOTIFICATION}")].get("emailed_at")


class Recorder:
    def __init__(self):
        self.sent: list[dict] = []

    def __call__(self, fields):
        self.sent.append(fields)


class FlakySend:
    """Raises once, then records every send."""

    def __init__(self):
        self.sent: list[dict] = []
        self.fail_next = True

    def __call__(self, fields):
        if self.fail_next:
            self.fail_next = False
            raise RuntimeError("smtp down")
        self.sent.append(fields)


def email_sent_lines(caplog):
    return [record for record in caplog.records if record.name == "notifications.delivery" and record.getMessage() == "email_sent"]


def one_batch(sqs, *bodies):
    sqs.batches.append([{"ReceiptHandle": f"h{i}", "Body": body} for i, body in enumerate(bodies)])


def test_a_delivery_sends_once_sets_emailed_at_and_deletes_the_message(inbox, ddb):
    sqs, send = FakeSqs(), Recorder()
    one_batch(sqs, job_body())
    worker = DeliveryWorker(sqs, inbox, QUEUE, send)
    assert worker.run_once() == 1
    assert len(send.sent) == 1
    assert send.sent[0]["notification_id"] == NOTIFICATION
    assert emailed(ddb) is not None
    assert sqs.deleted == ["h0"]


def test_a_redelivery_after_success_sends_again_but_keeps_the_first_mark_and_logs_once(inbox, ddb, caplog):
    caplog.set_level(logging.INFO, logger="notifications.delivery")
    sqs, send = FakeSqs(), Recorder()
    one_batch(sqs, job_body())
    one_batch(sqs, job_body())
    worker = DeliveryWorker(sqs, inbox, QUEUE, send)
    worker.run_once()
    first = emailed(ddb)
    worker.run_once()
    assert len(send.sent) == 2  # send runs before the mark, so a redelivery sends again (at-least-once)
    assert emailed(ddb) == first
    assert len(email_sent_lines(caplog)) == 1
    assert sqs.deleted == ["h0", "h0"]


def test_a_mark_that_finds_the_email_already_sent_still_deletes_and_does_not_log_again(caplog):
    class AlreadyEmailed:
        def mark_emailed(self, user_id, notification_id):
            return False

    caplog.set_level(logging.INFO, logger="notifications.delivery")
    sqs, send = FakeSqs(), Recorder()
    one_batch(sqs, job_body())
    DeliveryWorker(sqs, AlreadyEmailed(), QUEUE, send).run_once()
    assert len(send.sent) == 1
    assert sqs.deleted == ["h0"]
    assert email_sent_lines(caplog) == []


def test_a_failed_send_keeps_the_message_and_the_redelivery_sends_marks_and_logs_once(inbox, ddb, caplog):
    caplog.set_level(logging.INFO, logger="notifications.delivery")
    sqs, send = FakeSqs(), FlakySend()
    one_batch(sqs, job_body())
    one_batch(sqs, job_body())
    worker = DeliveryWorker(sqs, inbox, QUEUE, send)
    worker.run_once()
    assert send.sent == [] and emailed(ddb) is None and sqs.deleted == []
    worker.run_once()
    assert len(send.sent) == 1
    assert emailed(ddb) is not None
    assert sqs.deleted == ["h0"]
    assert len(email_sent_lines(caplog)) == 1


def test_the_receive_asks_for_five_messages_with_a_two_second_long_poll(inbox):
    sqs = FakeSqs()
    DeliveryWorker(sqs, inbox, QUEUE, Recorder()).run_once()
    assert sqs.receives == [{"QueueUrl": QUEUE, "MaxNumberOfMessages": 5, "WaitTimeSeconds": 2}]


def test_a_recipient_in_the_fail_list_is_not_sent_and_the_message_stays_for_redelivery(inbox, ddb):
    sqs, send = FakeSqs(), Recorder()
    one_batch(sqs, job_body())
    worker = DeliveryWorker(sqs, inbox, QUEUE, send, fail_for=frozenset({REC}))
    assert worker.run_once() == 1
    assert send.sent == []
    assert emailed(ddb) is None
    assert sqs.deleted == []


def test_a_failing_mark_after_the_send_leaves_the_message_and_the_worker_goes_on(inbox, ddb):
    class Down:
        def mark_emailed(self, user_id, notification_id):
            raise EndpointConnectionError(endpoint_url="https://127.0.0.1:9297")

    sqs, send = FakeSqs(), Recorder()
    one_batch(sqs, job_body(), job_body())
    worker = DeliveryWorker(sqs, Down(), QUEUE, send)
    assert worker.run_once() == 2
    assert len(send.sent) == 2  # the send ran first; the message stays, so the redelivery sends again
    assert sqs.deleted == []


def test_the_run_loop_survives_a_receive_error_and_stops_on_request(inbox):
    sqs = FakeSqs()
    stop = threading.Event()
    sqs.fail_receive = [RuntimeError("receive failed")]
    original = sqs.receive_message

    def receive_then_stop(**kwargs):
        result = original(**kwargs)
        if len(sqs.receives) >= 2:
            stop.set()
        return result

    sqs.receive_message = receive_then_stop
    worker = DeliveryWorker(sqs, inbox, QUEUE, Recorder(), stop_event=stop)
    worker.run()
    assert len(sqs.receives) == 2
