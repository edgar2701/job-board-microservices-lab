# Applications service notes

This service is the first Kafka consumer (`jobs.events`) and the first Spring Boot service.

## Run and test
- Setup: `just db-role applications && just jwt-dev-keys` (role `applications_svc`, shared key pair under `.state/jwt`).
- Run: `just applications-run` (`127.0.0.1:8084`, JSON logs, traces to Jaeger as service `applications` through the OpenTelemetry agent, events to `applications.events`, consumer group `applications.jobs` on `jobs.events`).
- Test: `just applications-test` (no containers); `just applications-test-integration` (Postgres through Testcontainers); `just applications-test-kafka` (Kafka integration tests against the dev broker; they fail when the broker is down).
- Demo: start `just auth-run`, `just jobs-run` and `just applications-run`, then `just applications-demo`. It logs in with the seed recruiter and seed candidate (run `just seed` or `just auth-provision` first; it creates no users), the recruiter creates a job, the candidate applies (retried while the replica lags), a second apply is 409, the recruiter accepts, the candidate reads `accepted` and tries to decide (403). It prints each status and never prints a password.

## Endpoints (root paths; the gateway strips `/applications/`)
- `POST /` `{job_id}` (candidate) → 201; recruiter 403; unknown job 404; closed job or duplicate 409.
- `GET /?limit=` (candidate, 1..100, default 20, newest first, no cursor) → own applications.
- `GET /{id}` → 200 for the applicant and the job's recruiter; any other caller 404 (existence is not revealed).
- `POST /{id}/withdraw` → 200 for the applicant; another candidate 404; a recruiter 403.
- `POST /{id}/decision` `{"decision":"accepted"|"rejected"}` → 200 for the owning recruiter; a candidate 403; another recruiter 404.
- Malformed ids 400. `GET /health` → 200 or 503 (the database ping is bounded to 2 s). Every error is `application/problem+json`.

Error codes by cause: wrong role 403, non-participant 404, malformed id 400.

## Events and consumer
- `applications.events`, key = application id, envelope `{id, type, version, occurred_at, trace_id, data}`, types `application.submitted|accepted|rejected|withdrawn`. The envelope id is the outbox row id. The Kafka header `traceparent` is the stored value.
- Relay: a simple version of section 1 of `docs/service-contract.md`. It takes advisory lock 7004, publishes batches of up to 50 rows in `seq` order, with `acks=all` and an idempotent producer. Each batch is one transaction.
- Consumer (section 2 of the contract, as implemented): values are consumed as `byte[]`, then decoded and validated in `JobEventProcessor`.
- Idempotency: `INSERT ... ON CONFLICT DO NOTHING` on `processed_events`. Zero rows inserted means duplicate, with no effect, in the same transaction as the effect.
- Poison (`PoisonMessageException`, no retry, straight to the DLQ): invalid UTF-8 or JSON, a value that is not a JSON object, trailing data after the JSON, missing envelope fields, non-canonical ids, a key that differs from `data.id`, `version` above 1 or below 1, `data.status` not `open` or `closed`.
- `known_jobs` rules: `job.created` inserts `open` and never reopens a job; `job.closed` sets `closed` and inserts an unseen job as `closed` using `data.owner_id`. An unknown `type` is skipped and acknowledged.
- Retries:
  - An infrastructure outage (`InfrastructureFailures.isInfrastructure`: database or socket unavailable, found anywhere in the cause chain) retries without end, 1 s doubling to 30 s. It never reaches the DLQ and the offset does not move.
  - Any other record failure retries 3 times (200 ms, 1 s, 5 s) before the DLQ.
  - Poison and Spring's fatal defaults (`ClassCastException`, `MessageConversionException`, ...) go to the DLQ at once.
- DLQ `jobs.events.dlq` receives the original value and exactly five headers: `x-original-topic`, `x-original-partition`, `x-original-offset`, `x-error` (simple class name of the cause), `x-attempts`. `x-attempts` is 1 when the handler does not retry the failure, 4 for an exhausted record retry; it is computed from the handler's own classification. Spring's default `kafka_dlt-*` headers are excluded. The DLQ partition is chosen by the producer.
- Commit after effect: the offset is committed only after `process` returns (manual ack). A failed DLQ publish blocks that partition; the offset is not skipped.

## Tracing
- The service has no span code of its own. `OutboxWriter` reads the current span context and stores it with the outbox row.
- Consumer spans come from the agent's kafka-clients instrumentation. When a record carries `traceparent`, the consumer span is a child of the producing request's span (observed for Jobs to Applications).
- The relay publishes on its own thread, so the publish is not part of the request trace. Its `traceparent` header is set from the stored value, with the agent's producer propagation off.

## Decisions and accepted limits
- Replica lag: a job created on Jobs returns 404 on apply until the consumer has applied `job.created`.
- `apply` reads `known_jobs` without a lock, so a job closed a moment earlier can still take an application.
- No pagination cursor (the list is newest first, with `limit` only). The relay has no quarantine and no retention.
- Flyway migrates the schema at boot.
- SQLSTATE 23505 is mapped to 409 inside the transactional `apply` method, before Spring rolls back. Nothing runs on the connection after the catch.
- Kafka is optional at startup: a blank `KAFKA_BOOTSTRAP_SERVERS` turns the listener and the relay off.
- Consumer group `applications.jobs` keeps its committed offsets when a topic is recreated (known limitation).
- A database outage pauses the consumer. The outage is retried without end (30 s cap) and the offset does not move, so `known_jobs` is stale until the database is back; the partition then catches up from its committed offset. The alternative (3 retries, then DLQ, then skip) would send valid events to the DLQ and advance the offset while `known_jobs` is stale, which loses data in the replica and needs a manual replay. Lag (`just lag applications.jobs`) shows the pause. A DLQ publish failure also blocks the partition.
- Relay stop: a stop request is checked before every row. The batch in flight rolls back before its next publish; rows not yet published stay pending with `attempts` unchanged. A row published just before the rollback is published again later (at-least-once). `KafkaEventPublisher` never creates a producer after `close()` (`IllegalStateException: publisher closed`).

## Spring Boot 4 / Spring 7 / Spring Kafka 4.2 surprises
- Starter names resolve as expected. `@AutoConfigureMockMvc` is in `org.springframework.boot.webmvc.test.autoconfigure`. Kafka autoconfiguration is in `org.springframework.boot.kafka.autoconfigure`.
- Jackson 3: `JsonMapper` is `tools.jackson.databind.json.JsonMapper`; annotations stay in `com.fasterxml.jackson.annotation`. Trailing tokens are rejected by default. `JsonNode.asString()` replaces `asText()`.
- `DelegatingOAuth2TokenValidator` is in `org.springframework.security.oauth2.core`; `SignatureAlgorithm` is in `oauth2.jose.jws`. Spring Security's stock `JwtTimestampValidator` already rejects a missing `exp`. `Jwt` rejects an `exp` not after `iat`.
- `spring.web.resources.add-mappings=false` with `NoResourceFoundException` handled in the advice gives problem+json 404.
- `ILoggingEvent.getKeyValuePairs()` is null for logstash `StructuredArguments`: assert on the encoder output.
- Hikari has no network-timeout setter in this version: the pgjdbc `socketTimeout` property is used.
- A bearer-token resolver must skip `/health`. Route-level `hasRole` gives 403 before the body is read.
- `ExponentialBackOffWithMaxRetries` is in `org.springframework.kafka.support`; `InvalidRecordException` is in `org.apache.kafka.common`.
- Spring Kafka 4.2 `DeadLetterPublishingRecoverer` adds ten default `kafka_dlt-*` headers. Remove them with `excludeHeader(HeadersToAdd.values())` and `setAppendOriginalHeaders(false)`.
- `DeadLetterPublishingRecoverer.setAppendOriginalHeaders(false)` does not stop the original `traceparent` header from being copied to the DLQ record. A record that has a `traceparent` header keeps it in the DLQ record. Known limitation, not fixed.
- `SmartLifecycle` needs `stop()` as well as `stop(Runnable)`.
- `DefaultErrorHandler` takes a per-failure back-off through `setBackOffFunction(BiFunction<ConsumerRecord, Exception, BackOff>)`. An `ExponentialBackOff` with the default elapsed time and attempts is already unlimited.
- The handler's `ExceptionMatcher` is an allow-list: `match` is true for a retried exception and false for a fatal or not-retryable one (the opposite of what the name suggests). `getExceptionMatcher()` is protected, so the handler is subclassed to read the decision for `x-attempts`.
- Spring Kafka's default fatal list (`ClassCastException`, `MessageConversionException`, `DeserializationException`) is not retried; these go straight to the DLQ with `x-attempts` 1.
- The `jsonb` column reformats the payload text, so the stored outbox payload is not byte-identical to the Java string.

## Versions
| Component | Version |
|---|---|
| JDK / Gradle wrapper | 21 / 9.9.4 |
| Spring Boot (starters, BOM) | 4.2.1 (Framework 7.1.1, Security 7.2.1, Spring Kafka 4.2.1, Tomcat 11.0.30) |
| kafka-clients (BOM) | 4.4.0 (works against a 4.3.2 broker); snappy-java 1.1.10.11 and lz4-java 1.11.4 are raised in `build.gradle.kts` |
| Flyway (BOM), flyway-database-postgresql | 12.11.0 |
| PostgreSQL JDBC (BOM) | 42.7.15 |
| HikariCP (BOM) | 7.1.0 |
| Logback (BOM), logstash-logback-encoder | 1.6.8, 9.0 |
| opentelemetry-api | 1.68.0 |
| Testcontainers PostgreSQL module (BOM) | 2.0.5 |
| OpenTelemetry Java agent | 2.34.0, sha256 pinned in `services/applications/gradle.properties` |
| Postgres (dev stack, test image) | 17 |

### OpenTelemetry agent download
- `downloadOtelAgent` (`services/applications/build.gradle.kts`) uses the same pin as Users. It downloads into `build/otel/`, verifies the sha256 before the jar is moved into place, discards a mismatch, deletes the temp file on any failure, and never commits the jar. Connect timeout 10 s, read timeout 30 s.
