# Service contract (all services, any language)

Cross-service rules for events, auth, HTTP, data stores, running, and locks. Items marked **[fixed]** are rules that do not change. Items marked **[default]** are defaults that may be changed. Where the code is more specific than this text, the code is authoritative. The Users service (`services/users`) is the reference implementation.

## 1. Events (producers)
- **[fixed]** Kafka is the only domain bus. SQS, SNS and DynamoDB are used inside a service, never as a second domain bus.
- Topic `<domain>.events`; dead letters go to `<domain>.events.dlq`; key = aggregate id (UUID string); value = JSON envelope `{"id","type","version","occurred_at","trace_id","data"}`:
  - `id`: UUID generated once, stable across retries, equal to the outbox row id.
  - `type`: `<entity>.<verb>` (for example `user.created`).
  - `version`: integer starting at 1. Bump it on incompatible `data` changes; additive changes keep it.
  - `occurred_at`: UTC ISO-8601 ending in `Z`.
  - `trace_id`: 32 hex characters, or `null`.
  - `data`: the full snapshot of the aggregate.
- Kafka headers: `traceparent` (W3C) and `content-type: application/json`. **Invariant:** the trace id in the header equals the value stored in the outbox row and the envelope `trace_id`. The OpenTelemetry Java agent needs `-Dotel.instrumentation.kafka.producer-propagation.enabled=false`. Python and Go services set the header from the stored value themselves and verify it.
- Write the business row and the outbox row in ONE transaction. A polling relay publishes in `seq` order under a Postgres advisory lock (one lock id per service), with `acks=all`, idempotence on, and at-least-once delivery. The Users service holds the full outbox design. Python and Go may use the simple version: same transaction, polling relay in `seq` order, `attempts` counted only for per-record errors. Quarantine and retention are optional.
- Topics are created from `config/kafka/topics.txt`; auto-create is off. The current topics are `users.events`, `jobs.events`, `applications.events` and `notifications.events`, each with a `.dlq` twin. Subscribe with these exact names. `auth` has no Kafka client and publishes no events. `search` consumes `jobs.events` and writes only to `jobs.events.dlq`.

## 2. Events (consumers) **[default]**
- Consumer group `<service>.<purpose>` (for example `applications.jobs`); `enable.auto.commit=false`; `auto.offset.reset=earliest`; each partition is processed sequentially.
- Values are consumed as `byte[]` (keys as String), so an invalid value is republished byte-for-byte to the DLQ. The processor decodes and validates the bytes itself.
- Commit the offset only AFTER the side effect is durable (at-least-once). The listener uses manual acknowledgement and acknowledges after the transactional `process` returns.
- Idempotency on envelope `id`:
  - Postgres services insert `processed_events(event_id uuid, consumer text, processed_at timestamptz, PRIMARY KEY (event_id, consumer))` with `INSERT ... ON CONFLICT DO NOTHING`, in the SAME transaction as the side effect. Zero rows inserted means a duplicate: no effect, and the offset is acknowledged.
  - DynamoDB services use a conditional put (`attribute_not_exists(pk)`). `notifications` has no separate event item: its inbox item is the dedupe. The key is derived from the event (`occurred_at` in milliseconds and the event id), so a redelivery computes the same key and the conditional put is refused. The item TTL is the inbox retention (30 days).
- Poison (no retry, straight to the DLQ): invalid UTF-8 or JSON, a value that is not a JSON object, trailing data after the JSON, missing envelope fields, non-canonical ids, a record key that differs from `data.id`, `version` below 1 or above the supported version 1, `data.status` not `open` or `closed`.
- Retry policy, decided per failure (no retry topics). Three classes:
  - **Infrastructure outage:** a failure whose cause chain holds a transient database or network exception (for example `TransientDataAccessException`, `CannotGetJdbcConnectionException`, `SQLTransientException`, `SQLRecoverableException`, `java.net.ConnectException` or `java.net.SocketException`). It retries without end, backing off from 1 s, doubling, to a 30 s cap. It never reaches the DLQ and never moves the offset, so the partition waits until the dependency returns and nothing is skipped.
  - **Record failure** (any other exception that is not poison): three retries at 200 ms, 1 s and 5 s, then the DLQ.
  - **Poison, and fatal framework errors** (for example `ClassCastException`, `MessageConversionException`): the DLQ at once, with no retry.
- The 30 s cap is far below `max.poll.interval.ms` (default 300 s), so a waiting partition does not leave the group.
- DLQ: publish the ORIGINAL value to `<topic>.dlq` with exactly five `x-*` headers, plus the record's `traceparent` copied unchanged when present, so a dead message can be traced back to the request that produced it. No other original header is copied, and the framework's default `kafka_dlt-*` headers are excluded because they carry the exception message and stack trace:
  - `x-original-topic`, `x-original-partition`, `x-original-offset`;
  - `x-error`: the simple class name of the cause, with no message and no payload;
  - `x-attempts`: `1` when the handler does not retry the failure (poison and fatal errors); `4` for record failures whose retries are exhausted (three retries after the first attempt). It is computed from the same classification that decides the retries. An outage never reaches the DLQ, so it has no `x-attempts`.
  - The DLQ partition is chosen by the producer.
- A failed DLQ publish blocks that partition: the offset is committed only after the DLQ publish succeeds, so nothing is skipped.
- Unknown `type`s are skipped and acknowledged BEFORE the key-versus-`data.id` check. A record the service does not understand is not judged by its key.
- Tracing: with the OpenTelemetry agent, the consumer span continues the trace from the record's `traceparent`. A service without the agent extracts `traceparent` itself.
- Business rules on top of this contract (for example, `job.created` never reopens a job and `job.closed` wins over any earlier state) belong to the owning service, not to this contract.

## 3. Auth and identity **[default]**
- RS256 only. The token must include `exp`, `iss=job-board-auth`, `aud=job-board`, and `sub` as a canonical 36-character UUID. Leeway is 30 s.
- Failures return 401 as `application/problem+json` with `WWW-Authenticate: Bearer`. A declared request body over 64 KB is answered with 413 before authentication runs, the same limit nginx applies. Ownership checks (403) happen before the body is read or anything is written.
- Claims issued by Auth: `iss`, `aud`, `sub`, `role`, `iat`, `exp`, `jti`. The lifetime is `exp = iat + TOKEN_TTL_SECONDS` (default `3600`). The `role` claim is `candidate` or `recruiter`, fixed when the account is provisioned by `auth.provision` (there is no registration). Jobs requires `recruiter` to publish a job; Applications requires `candidate` to apply. Users ignores `role`.
- All services share one development key pair in `.state/jwt/`: the private key (mode 600) is created by `just jwt-dev-keys`. `just dev-token <uuid> [candidate|recruiter]` mints a token with OpenSSL, without a JVM. Users reads `.state/jwt/public.pem`, so tokens from Auth or `just dev-token` are accepted by every service.
- A key change requires a restart; there is no JWKS or `kid` support yet (known limitation).
- Never trust identity headers. The gateway forwards `Authorization` unchanged.

## 4. HTTP conventions (minimum set)
- Required: `GET /health` (200 or 503, bounded to 2 s); `application/problem+json` errors with no stack traces or secrets; `X-Request-Id` (reuse a well-formed one, otherwise generate one, and echo it); a 64 KB body cap; 400 for malformed ids; no 5xx for bad input, including control characters.
- Logs: JSON lines on stdout with top-level `trace_id`, `span_id`, `request_id`, `method`, `path`, `status`, `duration_ms`.
- Optional `GET /metrics` (Jobs and Applications): Prometheus text, no token, loopback only, never routed by the gateway (nginx returns 404). Labels use the route template, never the raw path.

## 5. Data stores
- Postgres: one login role per service, `<name>_svc`, created by `just db-role <name>`. Never use the superuser. Pool size at most 4. Each service owns its migrations (Flyway, Alembic, goose or similar).
- Valkey: keys carry the `<service>:` prefix and a TTL. The cache falls back to the source of truth on any Valkey error.
- **AWS emulator (`https://127.0.0.1:9297`, hybrid and container mode)** **[default]**: `notifications` consumes `*.events` from Kafka, writes the per-user inbox to DynamoDB, and enqueues delivery jobs on SQS `notifications-send`, with DLQ `notifications-send-dlq` (`maxReceiveCount` 3).
  - Table `notifications_inbox`: partition key `pk` = `USER#<recipient_id>`; sort key `sk` = `N#<notification id>`, where the notification id is `YYYYMMDDTHHMMSSmmmZ_<event id>` (sortable and deterministic from the event). TTL attribute `ttl`, 30 days.
  - Queue visibility timeout: 30 s.
  - The live signal goes out on Valkey `notifications:user:<recipient_id>` and reaches clients through `GET /stream` (SSE, with `Last-Event-ID` replay of at most 100 items). An id older than the 30-day inbox retention, or a replay with more than 100 pending items, is refused with `400 application/problem+json` (`detail`: "Last-Event-ID can no longer be replayed") before the stream opens; no event is added to the stream. The Python consumer follows section 2's failure policy.
  - Two SSE frame types: `event: notification` (with `id`, stored in the inbox and replayed) and `event: state` (without `id`, not stored, not replayed, carries only `kind`, `application_id`, `job_id` and `status`). A state signal goes to both participants of the application (candidate and recruiter); if publishing a state signal fails, it is logged and not retried, and no SQS delivery is repeated.
  - Queues and tables are created idempotently at service startup. Names follow `<service>-<purpose>`.
  - Container mode: `notifications` runs with `network_mode: service:aws-emulator`, so it shares the emulator's network namespace and keeps the endpoint `https://127.0.0.1:9297`. The emulator's certificate covers `127.0.0.1`, not the name `aws-emulator`, and queue URLs point at `127.0.0.1`. Port `8086` is published by `compose.services.yaml`. The shared namespace belongs to one emulator start: after any emulator recreation, `notifications` must be recreated (`just services-up`).

## 6. Running and testing
- Recipes per service: `<svc>-run`, `<svc>-test`, `<svc>-test-kafka`. Integration tests that need the dev broker skip with a visible message, and fail when the matching `*_KAFKA_IT_REQUIRED` variable is set. Recipes load only the variables they need from `.env.host` and stop before building when a prerequisite (role, key, endpoint, port) is missing.
- Two run modes on the same ports (`127.0.0.1:8081` to `8086`) with the same demo:
  - **Hybrid:** services run on the host (`just <svc>-run`) and use no VM memory. A JVM service is capped with `-Xmx256m`.
  - **Container** (profile `services`, `compose.services.yaml`): the five services and nginx run as containers on `training-net`. Each is published on `127.0.0.1` only and listens on `0.0.0.0` only inside its own network. Recipes: `services-env` (writes the git-ignored `.state/containers.env`), `services-build`, `services-up`, `services-down`, `services-ps`.
  - Hybrid recipes never load the services file. `just down` does NOT stop service containers; use `just services-down`. A service runs in one mode at a time: its `*-run` recipe refuses a busy port.
- Memory limits per container: 448 MB for each JVM service, 192 MB for each Python service, 64 MB for Jobs (Go), 32 MB for nginx.
- Stale-CA rule (container mode): the emulator's CA changes on every start, and its network namespace changes whenever it is recreated. A plain restart regenerates the CA and wipes all queues and tables. After any emulator recreation or restart, run `just services-up`. Without it, `notifications` restarts in a loop with `CERTIFICATE_VERIFY_FAILED`, and port `8086` does not answer. TLS verification is never disabled.

## 7. Advisory lock ids (relays and migrations)

| Service | Lock id | Note |
|---|---|---|
| users | 7001 | Kotlin relay, `pg_try_advisory_xact_lock` |
| jobs | 7003 | Go relay (one key). The Go migration runner takes the two-key form `(7003, 0)`, a separate lock space. |
| applications | 7004 | Java relay, `pg_try_advisory_xact_lock` (one key) |
| notifications | 7005 | Reserved. The service has no Postgres client. |
| search | 7006 | Go migration runner only, two-key form `(7006, 0)`, a separate lock space. Search has no relay: it publishes nothing. |

**Go simple relay (`services/jobs/internal/outbox`).** It follows section 1's simple version: one batch per transaction in `seq` order under the lock, attempts counted only for per-record errors, no quarantine and no retention. The relay publishes over COMMITTED rows only, so a row with a higher `seq` can be published before a lower `seq` that has not committed yet; nothing is lost. Per-aggregate order holds because a later write to the same aggregate starts only after the previous write committed (row lock). `kadm` is a separate Go module, used only by the Kafka integration test.
