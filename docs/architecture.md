# Architecture

Reference for the Job Board microservices lab: components, data stores, event flows, and the networking and resource setup. Run it locally on Docker (Colima on macOS). Each service is built to practise a backend pattern: REST, outbox, Kafka, dead-letter queues, server-sent events (SSE), a distributed cache, resilience, tracing, and SLOs. Services are written in Python, Kotlin, Java, and Go.

---

## 1. Container diagram and flows

```mermaid
flowchart LR
    Client["Client / CLI (host 127.0.0.1)"]

    subgraph edge["Edge (Nginx)"]
        Nginx["nginx (:8088 -> :80)<br/>No JWT validation, 404 /metrics<br/>SSE proxy_buffering off<br/>split_clients 50/50 Notifications"]
    end

    subgraph apps["Application services"]
        Auth["auth (:8081)<br/>Python / FastAPI<br/>Issues RS256 JWT"]
        Users["users (:8082)<br/>Kotlin / Ktor<br/>Validates JWT | Outbox 7001"]
        Jobs["jobs (:8083)<br/>Go / net/http<br/>Validates JWT | Outbox 7003<br/>/metrics RED"]
        Apps["applications (:8084)<br/>Java / Spring Boot<br/>Validates JWT | Outbox 7004<br/>/metrics RED"]
        Search["search (:8085)<br/>Go / net/http<br/>Validates JWT"]
        NotifA["notifications (:8086)<br/>Python / FastAPI<br/>Validates JWT | network_mode: aws-emulator"]
        NotifB["notifications-b (:8096, scale-up)<br/>Python / FastAPI<br/>Validates JWT | network_mode: aws-emulator"]
    end

    subgraph data["Data (Postgres, Valkey, Kafka, DynamoDB/SQS in the emulator)"]
        PG[("postgres (:5432)<br/>DBs: auth, users, jobs,<br/>applications, search<br/>(max_connections=30)")]
        VK[("valkey (:6379)<br/>Cache + SSE Pub/Sub<br/>(volatile-lru, no disk)")]
        Kafka[("kafka KRaft (:9092 / :19092)<br/>Topics: users.events, jobs.events,<br/>applications.events,<br/>notifications.events (no producer or consumer)<br/>+ *.dlq (auto-create off)")]
        subgraph aws["aws-emulator (HTTPS :9297, CA per startup)"]
            DDB[("DynamoDB<br/>notifications_inbox (TTL 30d)")]
            SQS[("SQS<br/>notifications-send -> .dlq")]
        end
    end

    subgraph obs["Observability"]
        Jaeger["jaeger (:16686 / :4317 / :4318)<br/>Direct OTLP traces (no PII)"]
        Prom["prometheus (:9090)<br/>Scrape 15s + SLO burn alert"]
        Alloy["alloy (docker.sock)<br/>Container JSON logs"]
        Loki["loki (:3100)<br/>24h retention"]
        Grafana["grafana (:3000)<br/>RED and Logs dashboards<br/>(trace_id -> Jaeger)"]
    end

    %% Edge -> Services
    Client -->|"HTTP 127.0.0.1:8088"| Nginx
    Nginx -->|"/auth/*"| Auth
    Nginx -->|"/users/*"| Users
    Nginx -->|"/jobs/*"| Jobs
    Nginx -->|"/applications/*"| Apps
    Nginx -->|"/search/*"| Search
    Nginx -->|"/notifications/* and SSE /notifications/stream"| NotifA
    Nginx -->|"/notifications/* and SSE /notifications/stream (50%)"| NotifB

    %% Data per service
    Auth -->|"Postgres auth"| PG
    Auth -->|"auth:fail:* (throttle)"| VK

    Users -->|"Postgres users + outbox"| PG
    Users -->|"users:profiles:* (50s)"| VK
    Users -->|"users.events (key: user_id; no consumer)"| Kafka

    Jobs -->|"Postgres jobs + outbox"| PG
    Jobs -->|"jobs.events (key: job_id)"| Kafka

    Apps -->|"Postgres applications + known_jobs + processed_events + outbox"| PG
    Kafka -->|"jobs.events (group: applications.jobs)"| Apps
    Apps -->|"jobs.events.dlq"| Kafka
    Apps -->|"applications.events (key: app_id)"| Kafka

    Search -->|"Postgres search_jobs (GIN) + processed_events"| PG
    Kafka -->|"jobs.events (group: search.jobs)"| Search
    Search -->|"jobs.events.dlq"| Kafka

    Kafka -->|"applications.events (group: notifications.applications)"| NotifA
    Kafka -->|"applications.events (group: notifications.applications)"| NotifB
    NotifA -->|"applications.events.dlq"| Kafka
    NotifB -->|"applications.events.dlq"| Kafka

    NotifA -->|"PUT/GET/Update (127.0.0.1:9297)"| DDB
    NotifB -->|"PUT/GET/Update (127.0.0.1:9297)"| DDB
    NotifA -->|"Send/Poll (127.0.0.1:9297)"| SQS
    NotifB -->|"Send/Poll (127.0.0.1:9297)"| SQS

    NotifA -->|"notifications:user-name (300s) + pub/sub notifications:user:*"| VK
    NotifB -->|"notifications:user-name (300s) + pub/sub notifications:user:*"| VK

    %% Internal HTTP Notifications -> Users (read path)
    NotifA -->|"GET /{user_id} (retry+CB+bulkhead+cache)"| Users
    NotifB -->|"GET /{user_id} (retry+CB+bulkhead+cache)"| Users

    %% Observability
    Auth & Users & Jobs & Apps & Search & NotifA & NotifB -->|"OTLP HTTP :4318"| Jaeger
    Prom -->|"GET /metrics (host.docker.internal:8083, :8084)"| Jobs
    Prom -->|"GET /metrics (host.docker.internal:8083, :8084)"| Apps
    Alloy -->|"Push JSON logs"| Loki
    Grafana -->|"PromQL / LogQL / Traces"| Prom
    Grafana --> Loki
    Grafana --> Jaeger
```

---

## 2. Application services

There are six services in `services/`. Each runs in one of two modes, on the same host ports (`127.0.0.1:8081` to `8086`):
- **Hybrid** (`just <svc>-run`): the service runs natively on macOS and reaches the infrastructure at `127.0.0.1`.
- **Container** (`just services-up`, `services` profile in `compose.services.yaml`): the service runs inside `training-net`, listening on `0.0.0.0` inside its network and published to the host only on `127.0.0.1`.

| Service | Language and Runtime | Framework and Key Libraries | Port | Own Store (Role / Tables) | Valkey | Kafka (Producer / Consumer) | HTTP to others | Metrics |
|---|---|---|---|---|---|---|---|---|
| **auth** | Python `>=3.13` (`python:3.13.18-slim-bookworm`) | FastAPI, Uvicorn, `argon2-cffi`, `pyjwt`, `psycopg[binary]`, `redis` | `8081` | Postgres `auth` (`credentials`; pool max 4) | Throttle `auth:fail:<sha256(email)>:<ip>` (900 s window, fail-open) | **P:** none · **C:** none | None | No |
| **users** *(reference)* | Kotlin / JDK `21` (`eclipse-temurin:21`) | Ktor (Netty), HikariCP, Flyway, `kafka-clients`, `smart-cache` | `8082` | Postgres `users` (`users`, `outbox`; pool max 4) | Cache `users:profiles:<id>` (TTL 50s, plus 10s in memory, fail-open); notices on channel `users:inv` | **P:** `users.events` (`user.created`, `user.updated`, key `user_id`, lock `7001`) · **C:** none *(no consumer)* | None | No |
| **jobs** | Go `1.27` (`alpine:3.23`) | `net/http` (`ServeMux`), `pgx/v5`, `franz-go`, `golang-jwt/v5`, `prometheus/client_golang` | `8083` | Postgres `jobs` (`jobs`, `outbox`; pool max 4) | Not used | **P:** `jobs.events` (`job.created`, `job.closed`, key `job_id`, lock `7003`) · **C:** none | None | Yes (`GET /metrics` RED) |
| **applications** | Java `21` (`eclipse-temurin:21`) | Spring Boot, Spring Security OAuth2, Spring Kafka, Flyway, Micrometer Prometheus | `8084` | Postgres `applications` (`applications`, `known_jobs`, `processed_events`, `outbox`) | Not used | **P:** `applications.events` (`application.*`, key `app_id`, lock `7004`) · **C:** `jobs.events` (group `applications.jobs`, DLQ `jobs.events.dlq`) | None | Yes (`GET /metrics` RED) |
| **search** | Go `1.27` (`alpine:3.23`) | `net/http` (`ServeMux`), `pgx/v5`, `franz-go`, `golang-jwt/v5` | `8085` | Postgres `search` (`search_jobs` with `tsvector` + GIN index, `processed_events`; migration lock `(7006,0)`) | Not used | **P:** none (writes only to DLQ `jobs.events.dlq`) · **C:** `jobs.events` (group `search.jobs`) | None | No |
| **notifications** | Python `>=3.13` (`python:3.13.18-slim-bookworm`) | FastAPI, Uvicorn, `boto3`, `confluent-kafka`, `httpx`, `redis` | `8086` (`8096` in `notifications-b`) | **No Postgres.** DynamoDB `notifications_inbox` (TTL 30d) + SQS `notifications-send` / `notifications-send-dlq` (in `aws-emulator`) | Cache `notifications:user-name:<id>` (TTL 300s) + Pub/Sub `notifications:user:<id>` (SSE) | **P:** none (writes only to DLQ `applications.events.dlq`) · **C:** `applications.events` (group `notifications.applications`) | `GET users/{user_id}` (SSE and inbox read path) | No |

---

## 3. Infrastructure (`compose.yaml`, `compose.services.yaml`, `compose.scale.yaml`)

| Container | Image:Tag | Port (`127.0.0.1`) | Profile | RAM limit | Function and dependencies |
|---|---|---|---|---|---|
| **postgres** | `postgres:17-alpine` | `5432` | `core` | `128m` | Postgres engine (`max_connections=30`, `shared_buffers=32MB`, `wal_level=logical`). Used by `auth`, `users`, `jobs`, `applications`, `search`. |
| **valkey** | `valkey/valkey:8.0-alpine` | `6379` | `core` | `128m` | Cache (`--maxmemory 64mb`, `volatile-lru`, no persistence) and SSE pub/sub. Used by `auth`, `users`, `notifications` (`-b`). |
| **kafka** | `apache/kafka:4.3.2` | `9092` (host) / `19092` (network) | `events` | `768m` | Single KRaft broker (`auto-create=false`, heap `256m`). Event bus for `users`, `jobs`, `applications`, `search`, `notifications` (`-b`) and `kafka-ui`. No consumer on `users.events` or `notifications.events`. |
| **kafka-ui** | `ghcr.io/kafbat/kafka-ui:v1.5.1` | `8090` | `tools` | `512m` | Read-only web UI (`READONLY=true`, `-Xmx320m`) to inspect topics and lag of `kafka`. |
| **jaeger** | `jaegertracing/jaeger:2.23.0` | `16686` (UI), `4317` (gRPC), `4318` (HTTP) | `obs` | `384m` | OTLP receiver and trace UI (`GOMEMLIMIT=300MiB`, `/tmp` on tmpfs). Receives direct traces from the six services and from `telemetrygen`. |
| **prometheus** | `prom/prometheus:v3.16.0` | `9090` | `obs` | `256m` | Scrapes `/metrics` of `jobs` and `applications` via `host.docker.internal` every 15s; 6h TSDB retention on the container layer (no `tmpfs`). Evaluates `slo.yml`. |
| **grafana** | `grafana/grafana-oss:13.0.2` | `3000` | `obs` | `512m` | `red` and `logs` dashboards (anonymous Viewer, read only). Datasources: Prometheus, Loki (with derived field `trace_id` -> Jaeger) and Jaeger. |
| **loki** | `grafana/loki:3.7.10` | `3100` | `obs` | `384m` | JSON log store (TSDB on the container filesystem, 24h retention). Receives logs from `alloy`. |
| **alloy** | `grafana/alloy:v1.22.0` | — | `obs` | `256m` | Discovers `training` containers via `/var/run/docker.sock:ro` and sends JSON logs to `loki`. |
| **nginx** | `nginx:1.31.10-alpine` | `8088` | `gateway` | `32m` | Edge reverse proxy (`/auth/`, `/users/`, `/jobs/`, `/applications/`, `/search/`, `/notifications/`). Returns 404 for `/metrics`, disables buffering on `/notifications/stream`, and balances 50/50 to `notifications-b` when scaled. |
| **aws-emulator** | `training/aws-emulator:local` *(local build)* | `9297` (+ `8086` in container mode) | `aws` | `2g` | HTTPS AWS emulator (DynamoDB + SQS; no persistence). Used by `notifications` (`-b`), which shares its network namespace. |
| **telemetrygen** | `ghcr.io/open-telemetry/opentelemetry-collector-contrib/telemetrygen:v0.111.0` | — | `tools` | `64m` | Ephemeral container (`restart: "no"`) used by `just smoke-traces` to send five OTLP gRPC traces to `jaeger:4317`. |
| **gateway-stub** | `traefik/whoami:v1.12.0` | — | `gateway` | `16m` | Test responder with alias `jobs` in `training-net`. Must never run alongside the real `jobs` service. |

### Components absent by design
- **OTel Collector:** not part of the stack. Services export OTLP HTTP traces directly to `jaeger:4318` (or `127.0.0.1:4318` in hybrid mode).
- **Alertmanager:** not part of the stack. The `ServiceErrorBudgetBurn` alert is read in Prometheus (`/alerts`) or in the Grafana SLO panel.

---

## 4. Architectural patterns and key flows

### 4.1 Authentication and authorization (JWT RS256)
- **Issuance:** `auth` signs tokens with the private key in `.state/jwt/private.pem` (RSA, at least 2048 bits). Claims: `iss="job-board-auth"`, `aud="job-board"`, `sub` (canonical UUID), `role` (`candidate` | `recruiter`), `iat`, `exp`, `jti`. Token lifetime is set by `TOKEN_TTL_SECONDS` (default `3600`).
- **Validation:** `users`, `jobs`, `applications`, `search` and `notifications` validate locally with the public key in `.state/jwt/public.pem`, with 30 s leeway. `nginx` does not validate JWTs and sets `X-User-Id` to an empty value to prevent spoofing.
- **Authorization:** `jobs` requires `recruiter` to create and close job offers and checks `owner_id` (403). `applications` requires `candidate` to apply and withdraw, and the recruiter who owns the offer (in `known_jobs`) to decide.

### 4.2 Outbox pattern and Kafka messaging
- **Topics (`config/kafka/topics.txt`):** `users.events`, `jobs.events`, `applications.events`, `notifications.events`, and each one's `.dlq`, with 3 partitions each. `notifications.events` and its DLQ are created but no service produces or consumes them. `users.events` has a producer (`users`) and no consumer.
- **JSON envelope v1:** `{"id","type","version","occurred_at","trace_id","data"}`; partition key = `aggregate_id` (UUID).
- **Outbox relay:** implemented in `users` (lock key `7001`, quarantine after `MAX_ATTEMPTS = 10`), `jobs` (lock key `7003`, batch of 50) and `applications` (lock key `7004`, batch of 50). Each reads unpublished rows in `seq` order under `pg_try_advisory_xact_lock`, publishes with `acks=all` and idempotent writes, and propagates the `traceparent` stored in the row. On the JVM, producer trace propagation is disabled with `-Dotel.instrumentation.kafka.producer-propagation.enabled=false`.
- **Consumers and idempotency:**
  - `applications` (`applications.jobs`) and `search` (`search.jobs`) insert into `processed_events(event_id, consumer)` in the same SQL transaction as the side effect (`ON CONFLICT DO NOTHING`).
  - `notifications` (`notifications.applications`) uses a conditional write (`attribute_not_exists(pk)`) in DynamoDB, with `pk = USER#<id>` and `sk = N#<YYYYMMDDTHHMMSSmmmZ>_<event_id>`, and a 30-day TTL.
- **Error policy and DLQ:**
  - *Infrastructure outage:* retry without end, with exponential backoff from 1 s to a 30 s cap. The offset is not advanced and nothing is sent to the DLQ.
  - *Record error:* three retries (200 ms, 1 s, 5 s), then the DLQ with `x-attempts: 4`.
  - *Poison or fatal:* straight to the DLQ with `x-attempts: 1`.
  - *DLQ headers:* `x-original-topic`, `x-original-partition`, `x-original-offset`, `x-error` (class name only, no payload or message), `x-attempts`, and the original `traceparent` when present.

### 4.3 HTTP resilience (`notifications` -> `users`)
On the read routes (`GET /`, `POST /{id}/read`, and `GET /stream` replay and live), `UsersClient` resolves `actor_name` by calling `GET /{user_id}` on `users` with the reader's Bearer token:
- **Budget and timeouts:** overall deadline 1.5 s, per-attempt timeout 0.8 s, connect timeout 0.3 s.
- **Retries:** up to 3 attempts with full jitter (0.05 s to 0.4 s) on timeouts, transport errors, `429` or `5xx`.
- **Circuit breaker:** opens after 5 failures; resets after 10 s.
- **Bulkhead:** semaphore of 10 concurrent calls.
- **Cache:** Valkey `notifications:user-name:<user_id>`, TTL 300 s, read timeout 0.2 s, fail-open. `None` is never cached.
- **Fallback:** `actor_name` is `null` on any failure or when the circuit is open.

### 4.4 SSE, scaling, and the AWS emulator
- **SSE and Valkey Pub/Sub:** the `notifications` consumer publishes to `notifications:user:<recipient_id>`. The SSE hub subscribes to `notifications:user:*` and fans events out to active streams: at most 5 streams per user, a queue of 100 events per stream, and replay from DynamoDB through `Last-Event-ID`.
- **Nginx SSE and scaling:** `location /notifications/stream` disables `proxy_buffering` and `proxy_cache` and allows a 1 h read timeout. With `just scale-up` (`compose.scale.yaml`), `nginx` uses `split_clients "${request_id}"` (50/50) between `notifications` and `notifications-b`.
- **Email delivery (SQS):** the consumer enqueues to `notifications-send` (visibility timeout 30 s, `maxReceiveCount = 3`, then `notifications-send-dlq`). The delivery worker simulates the send, marks the inbox item as emailed in DynamoDB (at-least-once), and deletes the SQS message.
- **AWS emulator CA rule:** the CA is regenerated at every startup (`just aws-ca`), and its SAN covers only `localhost`, `127.0.0.1` and `::1`. `notifications` and `notifications-b` therefore share `network_mode: "service:aws-emulator"`, and `just services-up` recreates `notifications` after `aws-ca`.

---

## 5. Observability and resource budget

- **Traces (Jaeger):** OTel instrumentation in the six services: the Python `opentelemetry-instrument` agent, the Java agent (`2.34.0`, SHA-256 checked at build), and the Go SDK with `otelhttp` and `otelpgx`. Spans carry no PII; errors record only type or class names.
- **Metrics and SLO (Prometheus and Grafana):** `jobs` and `applications` expose `/metrics` (RED). `/health` and `/metrics` are excluded, and labels use route templates only. `slo.yml` computes `service:http_error_ratio:rate5m` and fires `ServiceErrorBudgetBurn` when the 5xx ratio exceeds `0.05` for `1m` (burn rate 5x on a 99% SLO).
- **Logs (Alloy, Loki, Grafana):** services write JSON to `stdout` with `trace_id`, `span_id`, `request_id`, `method`, `path`, `status`, `duration_ms`. Grafana links `trace_id` from Loki to Jaeger.
- **Postgres connection budget:** `max_connections=30` (27 usable after 3 reserved). The five services with Postgres each cap their pool at 4, for 20 connections in total. Scaling instances that use Postgres requires reviewing this limit.

---

## 6. Security and network boundaries

- **Loopback boundary:** all published ports bind `127.0.0.1`. No service publishes on `0.0.0.0` to the outside.
- **Container hardening (container mode, `compose.services.yaml`):** `no-new-privileges:true`, `pids_limit: 256`, `cap_drop: [ALL]`, `read_only: true` with `tmpfs` on `/tmp`.
- **Docker socket in Alloy:** mounting `/var/run/docker.sock` with `:ro` does not make the Docker API read-only. Treat `alloy` with the same trust as any container that holds the socket.
- **Jaeger:** no authentication on the UI or API. Protection relies on loopback binding and on keeping PII and secrets out of span attributes.

---

## 7. Known limitations

1. **`notifications.events` unused:** the topic and its DLQ exist, but no code produces or consumes them.
2. **`users.events` has no consumer.**
3. **Alloy log filter:** `config/alloy/config.alloy` matches `auth|users|jobs|applications|search|notifications|notifications-b`, so the logs of `search` and of the second Notifications instance are collected. Confirm in Loki after `docker compose restart alloy`; that check is pending because it needs the stack running.
4. **Event status values:** `notifications` consumes `applications.events` and accepts `submitted`, `accepted`, `rejected` and `withdrawn`. The contract's event description mentions `open` and `closed` states, which belong to `jobs.events`.
5. **Inconsistent `sub` validation:** `applications` accepts only lowercase hex in the `sub` UUID, while `users` accepts mixed case.
6. **Login throttle:** the counter is incremented before the password is checked and is cleared only on a successful login, so every attempt counts toward the limit.
7. **SLO panels without 5xx:** the SLO series are absent when no 5xx responses have occurred.
8. **Restart behaviour:** the `notifications` consumer thread does not restart after a non-Kafka exception. `auth`'s `/health` ping queue is unbounded.
9. **Key rotation:** a change of JWT key pair requires a service restart; there is no JWKS or `kid` support yet.
