# Notifications service notes (Python, FastAPI)

## What it does
- A Kafka consumer thread reads `applications.events` (group `notifications.applications`): parses the record, does a conditional put of the inbox item, enqueues the delivery job on SQS, publishes the live signal on Valkey, and commits after the effects.
- A delivery worker thread long-polls `notifications-send`, sends (simulated), and marks `emailed_at` once. The DLQ takes a message after 3 receives (`maxReceiveCount` 3).
- REST: `GET /` (inbox, cursor), `POST /{id}/read`, `GET /health`. SSE: `GET /stream`.
- Actor names come from Users (`GET /{id}` with the reader's token), behind a hand-written circuit breaker, bulkhead, retry with jitter, cache and a `null` fallback.
- Request bodies over 64 KB get 413 before routing or authentication.

## Design
- `UsersClient.display_names(ids, token, deadline=None)`: `deadline` is this call's budget in seconds; `None` keeps the constructor default (1.5 s). The stream passes 1.5 s.
- Live fan-out: one `psubscribe` (`notifications:user:*`) per process. Every successful (re)connection closes all subscriptions made before it. Each client that reconnects sends `Last-Event-ID` and receives the replay of what it missed, because pub/sub never replays gaps. If that replay cannot be served (more than 100 pending, or an id older than the 30-day retention), the stream answers `400` and the client reloads the first page instead of receiving a replay.
- Stream order: auth, then the `Last-Event-ID` check (400), then the slot check (429, five streams per user), then the replay (`query_after` with `limit=REPLAY_MAX`, consistent read, read before the 200 is sent; at most 100 items, and `400` instead when more are pending or the id is past the retention). A DynamoDB outage during replay is 503 with `Retry-After: 2` and the slot is released; any other replay error is a generic 500. Then the response. The subscription is taken before the replay; the live queue is drained after it. Ids already sent are skipped for the whole stream (a set, not a comparison of ids), so the duplicate publish of the dual write is also dropped.
- Expiry: auth allows 30 s of leeway at connect. A connect with a token already past `exp` queries nothing, sends no replay frame and ends at once. Every frame, replay or live, is checked against `exp` right before it is yielded, so a frame whose actor names come back after `exp` is not sent.
- Queue of 100 per subscription; a full queue closes the subscription and the client resumes by replay, unless that replay is refused with `400` (more than 100 pending, or the id is past the retention), in which case the client reloads the first page.
- Replay bound and retention (plan 16): `query_after` runs with `limit=REPLAY_MAX` (100) and asks DynamoDB for `Limit` = 101 minus the items already read, so at most 101 items are read. An id older than `TTL_DAYS` (30 days, measured against `clock()`) raises `ReplayUnavailable` before any query; 101 pending items raise it after the query. The route releases the slot and answers `400 application/problem+json`, `detail` = "Last-Event-ID can no longer be replayed", before the stream opens. No event is sent for that case. The web client drops `Last-Event-ID` on that 400 and reconnects without it.
- Heartbeat `: ping` every 15 s. The stream checks shutdown and the token `exp` at most every 0.5 s: it ends at `exp` (no leeway) and when the application stops.
- A stream dropped before its first frame never runs its generator's `finally`, so `open_stream` also attaches a `weakref.finalize` that releases the slot.
- Tracing: `opentelemetry-instrument`, as in Auth, with `OTEL_METRICS_EXPORTER=none` and `OTEL_LOGS_EXPORTER=none`. Instrumentation covers fastapi, redis, httpx, botocore and confluent-kafka.

## Scaling
- `just scale-up` starts a second instance, `notifications-b` (no published port), and points nginx at it. `just scale-down` removes it and restores the single-upstream routing. `just scale-check` runs the checks: health, start order, consumer group split, balance across instances, SSE fan-out.
- Balancing: nginx `split_clients` over `$request_id`, 50% to instance A and the rest to B, through the dynamic resolver. Without the scale file both upstreams are the same and the stack behaves as a single instance.
- No failover (known limitation): `split_clients` does not reroute. While one instance is stopped, its share of requests gets 502 until `just scale-down` or a restart.
- `just services-up` and `just services-down` remove `notifications-b` first. After any `just aws-up`, run `just services-up`, then `just scale-up` again.
- `notifications-b` shares the emulator's network namespace, so it must be removed before an emulator restart.
- The Alloy log pipeline collects only the five original services; read `notifications-b` logs with `docker logs`.
- `just demo` talks to `127.0.0.1:8084` and `:8086` directly, never through nginx, and its stream always sits on instance A. Balancing is checked by `scale-check`; SSE across instances is checked by the fan-out check in `scale-check`.
- Live fan-out is shared through Valkey pub/sub: every instance's `psubscribe` sees every publish, so one event reaches streams on all instances.

## Known limitations
- At-least-once: the delivery job is enqueued on every record (dual write), so the worker sends again after a crash between send and mark. SSE clients de-duplicate by the frame `id`, and the server drops ids already sent on that stream.
- A stream without `Last-Event-ID` is live only.
- A reconnect whose `Last-Event-ID` is newer than an older event that arrives late cannot recover that older event.
- The per-stream `seen` set lives as long as the stream (at most one token lifetime).
- Tested with one instance and with two instances behind the nginx gateway. Not tested: SSE reconnect to the other instance with `Last-Event-ID`, and a soak run.
- DynamoDB: conditional put, `UPDATED_OLD` and TTL were checked on the local emulator only, not on AWS.

## Container TLS and the AWS emulator
- The emulator must be started with `just aws-up`, and the CA it writes must be copied with `just aws-ca` (the CA changes on every start). Then run `just services-up`.
- If the emulator is recreated while the service still runs, the container keeps the old network namespace: the Mac port refuses connections, `/health` answers 503 `{"status":"down"}` with `EndpointConnectionError`, and Docker marks the container `unhealthy`.
- A stale CA makes the service fail closed: it never skips verification, fails on `CERTIFICATE_VERIFY_FAILED` at startup (table and queue setup) and exits 1. Docker restarts it in a loop. `just services-up` recreates it with the current CA; a forced recreate of `notifications` also recovers.

## Kafka outage in container mode
- With the broker stopped, containers stay `healthy`: the consumer retries without end, as the contract says, and rdkafka logs reconnect failures.
- After the broker returns, the consumer must rejoin its group. Allow about 20 s before expecting a new record to be consumed.

## Surprises
- Jaeger 2 query API: `/api/v3/services` and `/api/v3/traces`; the `/api/...` paths of older Jaeger return 404.
- The confluent-kafka instrumentation links the consume span to the producer context instead of parenting it. The `process` span is its own trace, with an OpenTelemetry span link to the Applications produce span whose trace id equals the record's `traceparent`.
- nginx does not pass `X-Accel-Buffering` on to the client. The route still sends it, and the gateway location disables buffering itself (`proxy_buffering off`), so SSE frames arrive without delay.
- A DLQ record keeps the original `traceparent` (checked with `ConfluentKafkaInstrumentor` active).
- The consumer reads only `applications.events` (topic fixed in `services/notifications/src/notifications/config.py`; DLQ `applications.events.dlq`). A poison record can only be written to that topic, so the junk-to-DLQ path is covered by `test_kafka_integration.py` on unique topics.
