# Job Board microservices lab

A job board built as six microservices in Python, Kotlin, Go and Java, running locally in Docker on a Mac. It is a lab for backend patterns: transactional outbox, Kafka with dead-letter topics, idempotent consumers, Server-Sent Events, caching, resilience, tracing and SLOs.

## Scope

- One user, one Mac, all published ports bound to `127.0.0.1`.
- Not production-ready. The credentials are local dummies.
- Known limitations are listed at the end of this file.

## Architecture

```mermaid
flowchart LR
    Client["Browser or curl<br/>127.0.0.1:8088"] --> GW["nginx gateway<br/>(forwards, does not check JWT)"]
    GW --> Auth["auth :8081"]
    GW --> Users["users :8082"]
    GW --> Jobs["jobs :8083"]
    GW --> Apps["applications :8084"]
    GW --> Search["search :8085"]
    GW --> Notif["notifications :8086"]

    Auth & Users & Jobs & Apps & Search --> PG[("Postgres")]
    Users -- "users.events" --> Kafka[("Kafka")]
    Jobs -- "jobs.events" --> Kafka
    Kafka -- "jobs.events" --> Apps & Search
    Apps -- "applications.events" --> Kafka
    Kafka -- "applications.events" --> Notif
    Notif --> AWS[("AWS emulator<br/>DynamoDB, SQS")]
    Notif -. "actor name (HTTP)" .-> Users
    Auth & Users & Notif --> VK[("Valkey<br/>cache, pub/sub")]
    Services["all services"] -. "OTLP traces" .-> Jaeger["Jaeger"]
```

Container, topic and data-store details are in [docs/architecture.md](docs/architecture.md).

## Services

| Service | Stack | Port | Responsibility |
|---|---|---|---|
| auth | Python 3.13, FastAPI | 8081 | Login only; there is no registration (the two seed accounts are provisioned). Issues RS256 JWTs. Argon2 password hashes. |
| users | Kotlin 2.4.21, Ktor 3.6.1 | 8082 | User profiles. Publishes `users.events`. |
| jobs | Go 1.27.5, `net/http` | 8083 | Recruiters publish and close job offers. Publishes `jobs.events`. Exposes `/metrics`. |
| applications | Java 21, Spring Boot 4.2.1 | 8084 | Candidates apply and withdraw; recruiters decide. Consumes `jobs.events`, publishes `applications.events`. Exposes `/metrics`. |
| search | Go 1.27.5, `net/http` | 8085 | Job search over Postgres full text (`tsvector` with a GIN index). Consumes `jobs.events`. |
| notifications | Python 3.13, FastAPI | 8086 | Consumes `applications.events`. Per-user inbox in DynamoDB, delivery queue in SQS, live SSE stream. |

The React web app in `web/` is served by the nginx gateway at `http://127.0.0.1:8088/`.

## Patterns and technologies

| Pattern or technology | Where it lives |
|---|---|
| JWT RS256: Auth signs, the other services verify with the shared public key | `services/auth/src/auth/main.py`; [service contract §3](docs/service-contract.md) |
| Transactional outbox with a polling relay under a Postgres advisory lock | `services/users` (`OutboxRelay.kt`), `services/jobs/internal/outbox`, `services/applications` (`OutboxRelay.java`); [contract §1](docs/service-contract.md) |
| At-least-once consumers with idempotency (`processed_events`, DynamoDB conditional put) | `services/applications`, `services/search`, `services/notifications/src/notifications/inbox.py`; [contract §2](docs/service-contract.md) |
| Dead-letter topics with `x-*` diagnostic headers | `services/applications/.../events/KafkaConfig.java`, `services/notifications/src/notifications/consumer.py`; [contract §2](docs/service-contract.md) |
| Timeouts, retries, circuit breaker, bulkhead and cache on an HTTP client | `services/notifications/src/notifications/users_client.py`, `resilience.py` |
| Live notifications: SSE over Valkey pub/sub, with `Last-Event-ID` replay | `services/notifications`; [architecture §4.4](docs/architecture.md) |
| Simulated horizontal scaling: two notification instances behind nginx | `compose.scale.yaml`, `config/nginx/templates/` |
| Tracing with OpenTelemetry, exported straight to Jaeger | `compose.yaml` (`jaeger`); [architecture §5](docs/architecture.md) |
| RED metrics, Prometheus SLO rules, Grafana dashboards, logs to Loki | `config/prometheus/`, `config/grafana/dashboards/`, `config/alloy/`, `config/loki/` |
| Integration tests against real dependencies | Testcontainers in the service test suites; `*-test-kafka` and `notifications-test-integration` recipes |
| API contracts | `docs/openapi/` (OpenAPI 3.1), `docs/asyncapi/` (AsyncAPI 3.0) |
| React SPA with a strict CSP and a same-origin API | `web/`; [docs/web-notes.md](docs/web-notes.md) |
| Local AWS emulator (DynamoDB and SQS) instead of real AWS | `Dockerfile.aws-emulator`; [docs/aws-emulator-notes.md](docs/aws-emulator-notes.md) |

## Requirements

- macOS on Apple silicon (arm64) only. Intel Macs and Linux are not supported: the AWS emulator RPM is aarch64-only, and the VM runs on Colima's `vz` backend.
- Homebrew packages: `colima docker docker-compose just jq kcat node` (`kcat` is used only for host Kafka checks; Node 22 or newer is needed for `just web-build`).
- Docker Compose as a CLI plugin. If `docker compose` is not found, add `"cliPluginsExtraDirs": ["/opt/homebrew/lib/docker/cli-plugins"]` to `~/.docker/config.json`.
- A Colima VM with 4 CPUs, 6 GiB of memory and 40 GiB of disk. VM flags only apply when the VM is created.

Toolchain versions, as the repository pins them (needed for hybrid mode and the test suites):

- **Go 1.27.5:** the `go` directive in `services/jobs/go.mod` and `services/search/go.mod`. No `toolchain` line is set. The service images build with `golang:1.27.5`.
- **Kotlin 2.4.21 and Gradle 9.9.4:** the Kotlin plugin version in `services/users/build.gradle.kts`; the Gradle wrapper (`gradle-9.9.4-bin`) in `services/users` and `services/applications`.
- **JDK 21:** the Java toolchain is 21 in `services/users/build.gradle.kts` (`jvmToolchain(21)`) and `services/applications/build.gradle.kts` (`JavaLanguageVersion.of(21)`). The Java service images build with `eclipse-temurin:21.0.13.1_2`.
- **Python 3.13:** `requires-python = ">=3.13"` and `.python-version` containing `3.13` in `services/auth` and `services/notifications`. No patch version is pinned for the host; the images use `python:3.13.18-slim-bookworm`.
- **uv:** not pinned on the host. The Auth and Notifications image builds use `ghcr.io/astral-sh/uv:0.13.10`.
- **Node 22 or newer:** `engines.node` is `>=22` in `web/package.json`. There is no `.nvmrc`. `just web-build` runs `npm ci` and needs it in container mode too.

## Quickstart (fresh clone, container mode)

This starts the infrastructure, the six services and nginx in containers, and the web app with seed data. Replace `https://github.com/edgar2701/job-board-microservices-lab.git` with the clone URL.

Before you start: Colima must be running before `just init`, because `init` needs the Docker daemon. The VM settings are saved when the VM is created, so later starts with `brew services start colima` reuse them.

Time: `just aws-up` downloads the emulator RPM, so it needs internet access. `just services-up` takes several minutes on a cold start.

```bash
git clone https://github.com/edgar2701/job-board-microservices-lab.git training && cd training
brew install colima docker docker-compose just jq kcat node
colima start --vm-type vz --mount-type virtiofs --cpu 4 --memory 6 --disk 40 --mount "$PWD"   # first time only: creates the VM
colima stop                                                # the VM is now managed as a service
brew services start colima                                 # start Colima from now on with this command
docker context use colima                                  # point Docker at the Colima VM
docker info >/dev/null && echo docker ok                   # if this fails, wait for the VM and retry

just init && just up && just topics-init && just health   # .env, Postgres, Valkey, Kafka, observability
for s in auth users jobs applications search; do just db-role $s; done   # per-service database roles
just jwt-dev-keys                                          # shared dev signing keys in .state/jwt
just aws-up                                                # AWS emulator and its per-start CA
just services-env                                          # writes .state/containers.env
just services-build                                        # builds the service images
just web-build                                             # before services-up: nginx mounts web/dist
just services-up                                           # services and gateway
for s in auth users jobs applications search notifications; do echo "$s $(curl -s -o /dev/null -w '%{http_code}' --max-time 3 http://127.0.0.1:8088/$s/health)"; done   # expect 200 for all six
just seed                                                  # two dummy accounts and 12 sample jobs (idempotent)
```

Then open **http://127.0.0.1:8088/** and log in as `seed-candidate@example.com` or `seed-recruiter@example.com` with the password `seed-lab-password-1` (local dummy accounts, see [Credentials](#credentials)).

Notes:

- `just --list` shows every recipe with a one-line description.
- `just up` starts the profiles listed in `COMPOSE_PROFILES` in `.env`. The default set is `core,events,obs` (observability included). The `aws` profile is not in that default, so `just aws-up` starts the emulator separately; to include it in `just up` and `just health`, add `aws` to `COMPOSE_PROFILES`.
- The gateway (nginx, port 8088) starts with `just services-up`, not with `just up`.
- `just down` does **not** stop the service containers. Use `just services-down` for those, then `just down` for the infrastructure.
- `just demo` runs an end-to-end story with the two seed accounts (run `just seed` first). It **creates a job, an application and notifications on every run**, and no users. Run it on purpose.

### Credentials

- `just init` generates `.env` with random secrets and `.env.host` with host-side URLs. `just jwt-dev-keys` generates the shared dev JWT signing keys in `.state/jwt`. `just services-env` writes `.state/containers.env`. None of these are printed.
- Never commit `.env*`, `.state/**` or `*.pem` files. Never share the output of `docker compose config` unless it is limited with `--services`: it prints passwords.
- `just seed` provisions the two local accounts, `seed-recruiter@example.com` and `seed-candidate@example.com`, with the published dummy password `seed-lab-password-1` (`just auth-provision` does the same in hybrid mode). There is no registration: these two accounts are the only ones. Set `SEED_PASSWORD` to use a different one. These credentials exist only in the local lab. Details are in [docs/web-notes.md](docs/web-notes.md). `just seed` needs the gateway up, so run it after `just services-up`.
- To query Postgres, use `just psql <db>` or `just sql <db> "<query>"`. They run inside the container and need no password. A client on the Mac is not set up by these docs.

## Hybrid mode (development)

In hybrid mode the services run natively on the Mac and use the Dockerized infrastructure. Use one mode at a time, because both bind ports 8081 to 8086.

```bash
just services-down                        # if container mode is running
just up && just aws-up
just jwt-dev-keys
for s in auth users jobs applications search; do just db-role $s; done
just auth-provision                       # the two seed accounts (repeatable; a second run keeps their user ids)
just auth-run                             # one terminal per service: auth-run, users-run, jobs-run, applications-run, search-run, notifications-run
just dev-token $(uuidgen) recruiter       # after jwt-dev-keys: prints a dev bearer token for a user id
```

Hybrid mode runs all six services on the Mac, including `notifications-run`, which needs `just aws-up` and the Valkey started by `just up`. No recipe starts the web gateway in hybrid mode; use container mode for the web app.

Each `<service>-run` recipe checks its own prerequisites and reports what is missing. After every `just aws-ca`, restart the hybrid services that use the emulator. Never bind a host service to `0.0.0.0`.

## Tests

```bash
just auth-test
just users-test
just jobs-test
just applications-test
just search-test
just notifications-test
just web-test && just web-lint
just web-check        # checks the running stack and the seed; run it after the quickstart
```

The recipes above need no containers. The integration tests have their own recipes and need Docker running:

```bash
just auth-test-integration
just users-test-integration
just jobs-test-integration
just applications-test-integration
just search-test-integration
just notifications-test-integration   # also needs the broker and the AWS emulator
just test-integration                 # all six, two at a time
```

These recipes and `just services-build` first run `just preflight`, which stops them when Docker is short on disk or memory. A full Docker disk stops the lab's Kafka.

GitHub Actions (`.github/workflows/ci.yml`) runs the unit suites, the linters and the integration tests that need only Docker on every pull request. The tests that need the broker or the AWS emulator skip there.

`.github/workflows/security.yml` analyzes the code with CodeQL and the dependencies with `govulncheck` and OSV-Scanner on every pull request, on `main` and once a week. On `main` it also sends the Gradle dependencies to GitHub, which cannot resolve them on its own.

The `*-test-kafka` recipes run only the Kafka tests and need the dev broker. Go and Gradle can report cached or up-to-date results without running anything; use `go test -count=1` or `./gradlew test --rerun-tasks` to force a real run.

## Ports

All published ports bind to `127.0.0.1`.

| Host port | Service |
|---|---|
| 5432 / 6379 | Postgres / Valkey (authentication required) |
| 9092 | Kafka, from the host (`kafka:19092` inside containers) |
| 4317 / 4318 / 16686 | Jaeger OTLP gRPC / OTLP HTTP / UI |
| 9090 / 3000 / 3100 | Prometheus / Grafana / Loki (`obs` profile) |
| 8081 to 8086 | The six services (hybrid or container mode) |
| 8088 | nginx gateway and web app (`gateway` profile) |
| 8090 | Kafka UI, read-only (`tools` profile, started with `just ui`) |
| 9297 | AWS emulator, HTTPS (`aws` profile) |

## Image versions

Images are pinned by tag in `compose.yaml`. The service Dockerfiles pin their base images by tag as well. The AWS emulator is not an image on a registry: it is built locally from the vendor's RPM, as the [AWS Emulator user guide](https://docs.aws.amazon.com/emulator/latest/userguide/getting-started-docker.html) describes. Its details and how to verify the package are in [docs/aws-emulator-notes.md](docs/aws-emulator-notes.md). The tags are mutable and are not digests (`@sha256:`), so a publisher can point a tag at a different image later.

| Component | Image |
|---|---|
| Postgres / Valkey | `postgres:17-alpine` / `valkey/valkey:8.0-alpine` |
| Kafka (KRaft, one broker) | `apache/kafka:4.3.2` |
| Jaeger / Prometheus / Grafana / Loki / Alloy | `jaegertracing/jaeger:2.23.0` / `prom/prometheus:v3.16.0` / `grafana/grafana-oss:13.0.2` / `grafana/loki:3.7.10` / `grafana/alloy:v1.22.0` |
| nginx / Kafka UI | `nginx:1.31.10-alpine` / `ghcr.io/kafbat/kafka-ui:v1.5.1` |
| Tools and stubs | `ghcr.io/open-telemetry/opentelemetry-collector-contrib/telemetrygen:v0.111.0` (`tools` profile, `just smoke-traces`) / `traefik/whoami:v1.12.0` (`gateway-stub`, `gateway` profile) |
| Service build bases | `golang:1.27.5-alpine3.24`, `alpine:3.23.4`, `eclipse-temurin:21.0.13.1_2` (JDK and JRE, alpine-3.23), `python:3.13.18-slim-bookworm`, `ghcr.io/astral-sh/uv:0.13.10` |
| AWS emulator | built locally from `Dockerfile.aws-emulator` on `public.ecr.aws/amazonlinux/amazonlinux:2023-minimal` |

## Limitations

- **Tags, not digests.** Images are pinned by tag, so a rebuild can pull different bytes than the last one. Pin by digest if a build must be reproducible.
- **The AWS emulator is not version-pinned.** `Dockerfile.aws-emulator` downloads the RPM from the emulator's LTS `latest` path and checks no checksum, so a rebuild can install a different version. This is the only input fetched from a moving path.
- **No licence inventory and no SBOM.** The repository has the MIT `LICENSE` for this project only. It has no list of third-party licences and no software bill of materials.
- **CI does not cover everything.** The tests that need the dev broker or the AWS emulator skip in GitHub Actions. Run them locally with `just test-integration`, after `just up` and `just aws-up`.

## Modes and operations

- **Container mode** (`just services-up`): all six services and nginx run on the `training-net` network. Each one is published on `127.0.0.1` only. Notifications shares the emulator's network namespace, because the emulator certificate covers only `localhost`, `127.0.0.1` and `::1`.
- **AWS emulator** (`just aws-up`, then `just aws-ca`): the CA is regenerated on every start, and the emulator keeps nothing across restarts, so services create their queues and tables at startup. After any emulator restart, run `just services-up` in container mode, or `just aws-ca` and restart the hybrid services in hybrid mode.
- **Resources:** `just stats` shows per-container memory and exits 1 on an OOM kill.
- **Scaling demo:** `just scale-up` starts a second Notifications instance behind nginx; `just scale-down` removes it.

## Troubleshooting

- **Gateway returns 502:** the upstream service is not listening. Check with `lsof -nP -iTCP:<port> -sTCP:LISTEN`.
- **Notifications restarts with `CERTIFICATE_VERIFY_FAILED`, or port 8086 does not answer:** the emulator restarted and its CA changed. Run `just services-up`. Restarting only the container does not help.
- **`just demo` fails with `job not found` right after startup:** the Kafka consumers have not received their partitions yet. Wait until `just lag applications.jobs` shows a consumer, then rerun.
- **The web app returns 404 or an empty page:** `web/dist` is missing. Run `just web-build && just web-up`.
- **Ports 8081 to 8086 are busy:** both modes are running. Stop one.
- **`FATAL: sorry, too many clients already`:** Postgres allows 30 connections (`max_connections=30`). Close extra `psql` sessions or hybrid instances.
- **Nothing responds after Mac sleep:** restart the VM with `brew services stop colima`, `colima stop` and `brew services start colima`, one at a time, then run `just up` and `just services-up`. Do not use `brew services restart colima`: it can restart Docker but leave the old VM running.
- **After moving the repo:** the Colima mount and `AWS_CA_BUNDLE` in `.env.host` still point at the old path. Update both, restart Colima, then run `just up` again.
- **`just init` says old volumes exist:** the volumes hold old passwords. `just nuke` deletes all data, so run it only when losing the local data is intended.

## Threat model

The boundary is the loopback interface on a single-user Mac.

- Jaeger has no authentication. Anything that can reach it can read its traces, and DNS rebinding can reach it from a browser. Spans must never contain PII or secrets.
- Alloy mounts the Docker socket read-only, but that does not make the Docker API read-only. Trust Alloy at the same level as Testcontainers' Ryuk container, which also mounts the socket.
- Auth signs JWTs. The other services verify them locally with the shared public key. nginx does not verify tokens and clears the `X-User-Id` header.

## Documentation

| Document | Contents |
|---|---|
| [docs/architecture.md](docs/architecture.md) | Container diagram, services, data stores, patterns, observability, known inconsistencies |
| [docs/runbook.md](docs/runbook.md) | Rules, daily startup, checks, diagnosis and shutdown |
| [docs/service-contract.md](docs/service-contract.md) | Event envelope, consumer and DLQ rules, auth, HTTP conventions, advisory lock IDs |
| [docs/web-notes.md](docs/web-notes.md) | Web app: build, seed, SSE client behavior, browser checks, known limits |
| [docs/aws-emulator-notes.md](docs/aws-emulator-notes.md) | Emulator version, behavior and measured resource use |
| [docs/auth-service-notes.md](docs/auth-service-notes.md), [users-service-notes.md](docs/users-service-notes.md), [jobs-service-notes.md](docs/jobs-service-notes.md), [applications-service-notes.md](docs/applications-service-notes.md), [search-service-notes.md](docs/search-service-notes.md), [notifications-service-notes.md](docs/notifications-service-notes.md) | Per-service notes: run, test and design decisions |
| [docs/logging-notes.md](docs/logging-notes.md), [docs/metrics-notes.md](docs/metrics-notes.md) | Log shipping and metrics |
| [docs/host-reachability-notes.md](docs/host-reachability-notes.md) | How the host and containers reach each other |
| `docs/openapi/`, `docs/asyncapi/` | REST and event contracts, one file per service |
| `docs/api-curl.md`, `bruno/` | Example requests: curl commands, and a Bruno collection |

## Known limitations

- **Single user, single broker.** Kafka runs as one broker, so replication and leader election are not exercised. Valkey and the AWS emulator keep no data across restarts, by design.
- **Web app limits** ([docs/web-notes.md](docs/web-notes.md)): the access token lives in `sessionStorage`, so scripts on the same origin can read it. Search results show no total. The web UI lists jobs for every role but cannot publish jobs. Browsers allow six HTTP/1.1 connections per origin, so several open SSE streams can block other requests. Events with a lower ID than the last one seen are not replayed. Background tabs throttle timers.
- **Observability gaps:** services send OTLP straight to Jaeger, with no OpenTelemetry Collector. There is no Alertmanager, so the burn-rate alert shows only in Prometheus. SLO panels show "No data" when there are no 5xx responses. The Alloy log filter keeps the `auth`, `users`, `jobs`, `applications`, `search` and `notifications` containers, and the second Notifications instance (`notifications-b`).
- **Recovery and consistency:** some services do not recover on their own after a dependency outage, and some code and docs disagree. [docs/architecture.md §7](docs/architecture.md) lists the known items.
- **Unused topic:** `notifications.events` is listed in `config/kafka/topics.txt`, but no service produces or consumes it.
- **Demo recipes** (`just demo`, the `*-demo` recipes, `web-sse-check`) create jobs, applications and notifications on every run, under the seed accounts. They never create users. `just demo-clean apply` does not remove those jobs and applications; it only removes their Search rows (see [docs/runbook.md](docs/runbook.md)).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Every commit needs a `Signed-off-by` line (`git commit -s`).

## License

[MIT](LICENSE). Third-party notices are in [NOTICE](NOTICE).

## Disclaimer

This is an unofficial educational project. It is not affiliated with, endorsed by or sponsored by Amazon Web Services, Apache Software Foundation, Grafana Labs, Jaeger, the CNCF, the Eclipse Foundation, or any other organisation whose name appears here. Product names are used only to describe compatibility. The companies in the seed data (`scripts/seed-jobs.json`) are fictional.
