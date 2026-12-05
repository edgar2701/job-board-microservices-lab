"""In-memory stand-ins for the low-level DynamoDB client, for unit tests only.

They implement exactly the calls and expressions the code under test uses, with the
DynamoDB behaviours that matter: LastEvaluatedKey comes back when Limit is reached, an
optional page cap returns fewer items than asked, UPDATED_OLD returns only the updated
attributes that existed before, and a failed condition raises ConditionalCheckFailedException.
"""

import re

from botocore.exceptions import ClientError

_IF_NOT_EXISTS = re.compile(r"SET (\w+) = if_not_exists\(\1, :(\w+)\)")


def client_error(code: str, message: str = "boom", status: int = 400) -> ClientError:
    return ClientError(
        {"Error": {"Code": code, "Message": message}, "ResponseMetadata": {"HTTPStatusCode": status}},
        "Op",
    )


class FakeDynamo:
    def __init__(self, page_cap: int | None = None):
        self.items: dict[tuple[str, str], dict] = {}
        self.page_cap = page_cap
        self.queries = 0

    def put_item(self, TableName, Item, ConditionExpression=None, **_):
        key = (Item["pk"]["S"], Item["sk"]["S"])
        if ConditionExpression == "attribute_not_exists(pk)" and key in self.items:
            raise client_error("ConditionalCheckFailedException", "exists")
        self.items[key] = dict(Item)
        return {}

    def query(
        self,
        TableName,
        KeyConditionExpression,
        ExpressionAttributeValues,
        ScanIndexForward=True,
        Limit=None,
        ExclusiveStartKey=None,
        ConsistentRead=False,
    ):
        self.queries += 1
        assert KeyConditionExpression in ("pk = :pk", "pk = :pk AND sk > :after"), KeyConditionExpression
        pk = ExpressionAttributeValues[":pk"]["S"]
        keys = sorted((k for k in self.items if k[0] == pk), key=lambda k: k[1], reverse=not ScanIndexForward)
        if ":after" in ExpressionAttributeValues:
            after = ExpressionAttributeValues[":after"]["S"]
            keys = [k for k in keys if k[1] > after]
        if ExclusiveStartKey is not None:
            start = ExclusiveStartKey["sk"]["S"]
            keys = [k for k in keys if (k[1] < start if not ScanIndexForward else k[1] > start)]
        take = keys if Limit is None else keys[:Limit]
        if self.page_cap is not None:
            take = take[: self.page_cap]
        response = {"Items": [dict(self.items[k]) for k in take], "Count": len(take)}
        if take and (len(take) < len(keys) or (Limit is not None and len(take) == Limit)):
            last = take[-1]
            response["LastEvaluatedKey"] = {"pk": {"S": last[0]}, "sk": {"S": last[1]}}
        return response

    def update_item(
        self,
        TableName,
        Key,
        UpdateExpression,
        ExpressionAttributeValues,
        ConditionExpression=None,
        ReturnValues="NONE",
        **_,
    ):
        key = (Key["pk"]["S"], Key["sk"]["S"])
        if ConditionExpression == "attribute_exists(pk)" and key not in self.items:
            raise client_error("ConditionalCheckFailedException", "missing")
        match = _IF_NOT_EXISTS.fullmatch(UpdateExpression)
        assert match, UpdateExpression
        attr, placeholder = match.group(1), match.group(2)
        item = self.items.setdefault(key, {"pk": Key["pk"], "sk": Key["sk"]})
        old = {name: dict(value) for name, value in item.items()}
        if attr not in item:
            item[attr] = ExpressionAttributeValues[f":{placeholder}"]
        if ReturnValues == "UPDATED_OLD":
            return {"Attributes": {attr: old[attr]} if attr in old else {}}
        if ReturnValues == "ALL_NEW":
            return {"Attributes": dict(item)}
        return {}


class FakeSqs:
    """Records the SQS calls the consumer and the delivery worker make."""

    def __init__(self):
        self.sent: list[dict] = []
        self.fail_send = 0
        self.deleted: list[str] = []
        self.receives: list[dict] = []
        self.batches: list[list[dict]] = []
        self.fail_receive: list[Exception] = []
        self.fail_delete = 0

    def send_message(self, QueueUrl, MessageBody, **_):
        if self.fail_send:
            self.fail_send -= 1
            raise client_error("InternalServerError", "boom", status=500)
        self.sent.append({"QueueUrl": QueueUrl, "body": MessageBody})
        return {"MessageId": str(len(self.sent))}

    def receive_message(self, **kwargs):
        self.receives.append(kwargs)
        if self.fail_receive:
            raise self.fail_receive.pop(0)
        if self.batches:
            return {"Messages": self.batches.pop(0)}
        return {}

    def delete_message(self, QueueUrl, ReceiptHandle):
        if self.fail_delete:
            self.fail_delete -= 1
            raise client_error("ServiceUnavailable", "down", status=503)
        self.deleted.append(ReceiptHandle)


class RecordingPublisher:
    def __init__(self, fail: bool = False):
        self.published: list[tuple[str, dict]] = []
        self.fail = fail

    def publish(self, user_id, payload):
        if self.fail:
            raise RuntimeError("valkey down")
        self.published.append((user_id, payload))


class FakeMessage:
    """A confluent-kafka Message look-alike (value, key, headers and position)."""

    def __init__(self, value, key=b"a0000000-0000-4000-8000-000000000001", headers=None, topic="applications.events", partition=0, offset=0):
        self._value = value
        self._key = key
        self._headers = headers
        self._topic = topic
        self._partition = partition
        self._offset = offset

    def value(self):
        return self._value

    def key(self):
        return self._key

    def headers(self):
        return self._headers

    def topic(self):
        return self._topic

    def partition(self):
        return self._partition

    def offset(self):
        return self._offset

    def error(self):
        return None


class FakeKafkaConsumer:
    """Serves queued messages; when the queue is empty it runs on_empty (typically sets the stop event)."""

    def __init__(self, messages=(), on_empty=None, events=None):
        self.queue = list(messages)
        self.on_empty = on_empty
        self.events = events if events is not None else []
        self.commits: list[int] = []
        self.commit_errors: list[Exception] = []
        self.subscribed: list[str] = []
        self.on_revoke = None
        self.closed = False

    def subscribe(self, topics, on_revoke=None, **_):
        self.subscribed = list(topics)
        self.on_revoke = on_revoke

    def assignment(self):
        return ["tp-0"]

    def pause(self, partitions):
        self.events.append("pause")

    def resume(self, partitions):
        self.events.append("resume")

    def poll(self, timeout=None):
        if self.queue:
            return self.queue.pop(0)
        if self.on_empty is not None:
            self.on_empty()
        return None

    def commit(self, message=None, asynchronous=True):
        if self.commit_errors:
            raise self.commit_errors.pop(0)
        self.commits.append(message.offset())
        self.events.append(f"commit {message.offset()}")

    def close(self):
        self.closed = True


class FakeProducer:
    """Holds produced records until flush; flush returns the number still queued (0 = all delivered).
    delivery_errors holds, per delivered record in order, the error the callback reports (None = ok)."""

    def __init__(self, flush_results=(), buffer_errors=0, delivery_errors=(), events=None, produce_errors=()):
        self.produced: list[dict] = []
        self.flush_results = list(flush_results)
        self.buffer_errors = buffer_errors
        self.delivery_errors = list(delivery_errors)
        self.produce_errors = list(produce_errors)  # raised by produce() in order, before anything is queued
        self.events = events if events is not None else []
        self._pending: list = []

    def produce(self, topic, key=None, value=None, headers=None, on_delivery=None):
        if self.produce_errors:
            raise self.produce_errors.pop(0)
        if self.buffer_errors:
            self.buffer_errors -= 1
            raise BufferError("local queue full")
        self.produced.append({"topic": topic, "key": key, "value": value, "headers": headers})
        self._pending.append(on_delivery)

    def flush(self, timeout=None):
        remaining = self.flush_results.pop(0) if self.flush_results else 0
        self.events.append(f"flush {remaining}")
        if remaining == 0:
            for callback in self._pending:
                error = self.delivery_errors.pop(0) if self.delivery_errors else None
                callback(error, None)
            self._pending = []
        return remaining

    def poll(self, timeout=None):
        return 0
