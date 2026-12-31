# Users service notes

## What the service does

Kotlin + Ktor (Netty), run on the host in hybrid mode, bound to `127.0.0.1:8082` only. Profiles over REST (`POST /`, `GET /{id}`, `PATCH /{id}`, `GET /health`; the gateway strips `/users/`). Plain JDBC (HikariCP, pool max 4), Flyway migrations, no ORM. A profile write and its outbox row share one transaction; a polling relay publishes outbox rows to Kafka topic `users.events`. Profiles are cached with smart-cache: 10 s in memory and 50 s in Valkey. RS256 JWT verified locally. The OpenTelemetry Java agent provides traces (Jaeger) and `trace_id` / `span_id` in the log MDC.

## Run, test, token

| Action | Command |
|---|---|
| Database role (once, or to reset the password) | `just db-role users` (writes `USERS_DATABASE_URL` to `.env.host`) |
| Dev signing keys (once) | `just jwt-dev-keys` (shared pair in `.state/jwt/`, never overwritten) |
| Run | `just users-run` (builds `installDist` and `downloadOtelAgent`, then starts the service with `-javaagent`) |
| Default tests (no containers) | `just users-test` |
| Integration tests (Testcontainers) | `just users-test-integration` (`scripts/env.sh` is sourced by the recipe) |
| Broker test only | `just users-test-kafka` (fails when the dev broker is down) |
| Dev token | `just dev-token <uuid>` (RS256, `iss=job-board-auth`, `aud=job-board`, 1 h) |

Ports: service 8082 (loopback), gateway 8088 `/users/` (profile `gateway`), Jaeger UI 16686, Kafka 9092.

### Environment

| Variable | Where | Meaning |
|---|---|---|
| `DATABASE_URL` | set by `users-run` from `USERS_DATABASE_URL` | `postgresql://users_svc:...@127.0.0.1:5432/users`; required, no default |
| `PORT` | `users-run` | 8082 |
| `JWT_PUBLIC_KEY_FILE` | `users-run` | `.state/jwt/public.pem`; unset or unreadable aborts startup |
| `VALKEY_URL` | `.env.host` | optional; absent means no cache; validated at startup, never echoed |
| `KAFKA_BOOTSTRAP_SERVERS` | `.env.host` | optional; absent means the relay does not run and the outbox fills up |
| `USERS_EVENTS_TOPIC` | optional | default `users.events` |
| `OTEL_SERVICE_NAME` | `users-run` | `users` |
| `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_PROTOCOL` | `.env.host` | `http://127.0.0.1:4318`, `http/protobuf` |
| `OTEL_METRICS_EXPORTER`, `OTEL_LOGS_EXPORTER` | `users-run` | `none` (traces only) |
| `JAVA_OPTS` | `users-run` | `-Xmx256m -javaagent:build/otel/opentelemetry-javaagent.jar -Dotel.javaagent.logging=application -Dotel.instrumentation.kafka.producer-propagation.enabled=false` |

## Operations

**Startup and shutdown.** The HTTP port is bound before the relay starts. If `127.0.0.1:8082` is taken, the service prints `users: port 8082 is already in use` and exits 1 without starting the relay. `SIGTERM` runs one ordered shutdown: the HTTP server (1 s grace, 5 s timeout), the relay (up to 10 s for its in-flight batch), then the Kafka producer, Valkey and the database pool. A step that fails is logged by class and does not skip the others. The pid for `kill -TERM` comes from `pgrep -f jobboard.users.MainKt`.

**Quarantined outbox rows.** A row whose per-record failures reached 10 is skipped until someone resets it. Check the rows first:

```sh
just sql users "select seq, type, last_error from outbox where published_at is null and attempts >= 10"
```

After fixing the cause (for example an oversized record), return the rows to the queue:

```sh
just sql users "update outbox set attempts = 0, last_error = null where published_at is null and attempts >= 10"
```

Systemic failures (broker, ACL, producer) never quarantine, so they need no reset: the relay retries by itself once the broker or the ACL is fixed.

## Decisions and accepted limits

- **Profile cache:** `SmartCachedUsers` over the smart-cache library, `tiered` mode: memory (10 s), then Valkey `users:profiles:<id>` (50 s, protobuf), then Postgres.
- **Staleness:** a read that coincides with a PATCH can put the old value back, and another instance can serve its copy while Valkey is down. Both are bounded by 60 s (50 + 10). Read-your-writes after PATCH is not guaranteed.
- **Valkey degradation:** 200 ms per request. The first failure starts the outage mode of the library: reads use memory and Postgres, and Valkey is tried every 5 s. Refused credentials at startup mean no cache until a restart. A refused invalidation still answers 200: the library retries the delete in the background, and a listener logs the refused changes and the start and end of each outage. Any Valkey error gives the database answer, never a 5xx. `VALKEY_URL` accepts database 0 only.
- **Plaintext email in the cache:** the cache stores `email` for 60 s. Accepted: Valkey is loopback-only and password-protected (dev lab). Valkey `AUTH` appears in traces as `AUTH ?`; the masking of other command arguments (such as `SET`) is not verified.
- **At-least-once delivery:** a crash between publish and commit republishes the batch. Consumers dedupe on envelope `id`, which is generated once at insert and never changes.
- **Relay failures are per record or systemic:** only per-record errors count an attempt, and a row with 10 is quarantined (skipped, logged at ERROR once a minute). Per-record: `RecordTooLargeException`, Kafka `SerializationException`, `InvalidRecordException`, `CorruptRecordException` (it extends `RetriableException` in Kafka, but it is named per-record on purpose), and a kotlinx.serialization failure while building the message. Everything else is systemic: retriable errors (timeouts, network, metadata), authorization (`TopicAuthorizationException`, `ClusterAuthorizationException`), `InvalidTopicException`, producer fencing (`ProducerFencedException`, `OutOfOrderSequenceException`, `InvalidProducerEpochException`) and unknown `KafkaException`s. A systemic failure never counts an attempt, sets `last_error`, logs one ERROR a minute with the exception class and message (never the payload), backs off 2 s and asks the publisher to reset its producer. An outage of any length or a broken ACL never quarantines a healthy row.
- **Relay liveness:** a relay loop that ends without a stop request is logged once at ERROR, and `/health` answers 503 `{"status":"down","relay":"stopped"}` until the service restarts.
- **Single relay:** the relay takes `pg_try_advisory_xact_lock(7001)`; a second relay skips the cycle. Only one relay runs at a time.
- **Kafka producer:** `acks=all`, idempotent, `request.timeout.ms=3000`, `delivery.timeout.ms=8000`, `max.block.ms=3000`, `linger.ms=0`. After a systemic failure the relay calls `reset()`, which closes the producer and creates a fresh one on the next publish.
- **Trace header:** the agent's Kafka producer propagation is disabled (`-Dotel.instrumentation.kafka.producer-propagation.enabled=false`). With it on, the Kafka `traceparent` header could carry a different trace id than the stored one. The relay sets the header from the stored value.
- **Access log:** the Ktor call-log entry is a JSON string stored in the `message` field, so `method`, `path`, `status` and `duration_ms` are not top-level fields. Changing this needs structured logging in the service code.
- **Email privacy:** `email` is returned only to the owner (`sub == id`). Nobody can register an address: the only accounts are the two seed accounts, provisioned by Auth, so email squatting is not possible in this lab. A verified email claim is still missing from Auth.
