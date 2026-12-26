# Runbook: job-board lab

How to start, verify, operate, diagnose and shut down the stack on a Mac. Run everything from the repository root with `just` (`just --list` shows the recipes).

Design details are in `docs/architecture.md`; the API contract is in `docs/service-contract.md`.

## 1. Map

| Component | Port (`127.0.0.1`) | Health | Container |
|---|---|---|---|
| Auth (Python) | 8081 | `/health` | `training-auth-1` |
| Users (Kotlin) | 8082 | `/health` | `training-users-1` |
| Jobs (Go) | 8083 | `/health`, `/metrics` | `training-jobs-1` |
| Applications (Java) | 8084 | `/health`, `/metrics` | `training-applications-1` |
| Search (Go) | 8085 | `/health` | `training-search-1` |
| Notifications (Python) | 8086 | `/health` | `training-notifications-1` |
| Gateway nginx and React web | 8088 | `/<service>/health` | `training-nginx-1` |
| Postgres / Valkey / Kafka | 5432 / 6379 / 9092 | `just health` | |
| AWS emulator (HTTPS) | 9297 | `just aws-health` | `training-aws-emulator-1` |
| Jaeger UI / OTLP | 16686 / 4317, 4318 | | |
| Prometheus / Grafana / Loki | 9090 / 3000 / 3100 | | |
| Kafka UI (read-only) | 8090 | `just ui` starts it | |

Compose profiles: the `COMPOSE_PROFILES` variable in `.env` decides which profiles `up` and `health` start.

## 2. Rules before touching anything

- **Secrets:** do not print `.env*`, `.state/**` or `*.pem`. Do not run `docker compose config` without `--services`.
- **Data:** `just nuke`, `down -v`, `volume rm` and `just demo-clean apply` destroy data. Run them only when losing that data is intended.
- **Colima:** it runs as the `sh.brew.colima` service. To restart the VM, run `brew services stop colima`, `colima stop` and `brew services start colima`, one at a time. `brew services restart colima` can restart Docker but leave the old VM running; `colima ssh -- uptime` shows whether the VM is new. Do not start Colima from a shell session that may end: the VM stops when that session ends.
- **Loopback:** every published port binds to `127.0.0.1`.
- **Demos:** `just demo`, `*-demo` and `just web-sse-check` create jobs, applications and notifications on every run, under the two seed accounts. They never create users, and they need `just seed` (containers) or `just auth-provision` (hybrid) first.
- **Verification:** `exit 0` is not enough. Go prints `(cached)` and Gradle prints `UP-TO-DATE` when they run nothing. Use `go test -count=1` or `./gradlew test --rerun-tasks`.

## 3. Startup (container mode)

Requires the initial installation (section 8).

```bash
colima list                    # should show Running, 4 CPU, 6GiB
brew services start colima     # only if it is stopped

just up                        # Postgres, Valkey, Kafka and observability
just aws-up                    # AWS emulator and its CA
just services-up               # six services and nginx (several minutes on a cold start)
```

Wait until the consumer groups have members. Old members can keep partitions for a short time after a restart; a demo run in that window fails with `job not found`.

```bash
just lag applications.jobs
just lag notifications.applications
just lag search.jobs
```

`just aws-up` is part of this sequence because the emulator is stopped at first. If you run it while container mode is already up, always follow it with `just services-up`.

## 4. Verification

```bash
just health                    # infrastructure (does not cover the services)
just services-ps               # health and memory of the services
for s in auth users jobs applications search notifications; do
  echo "$s $(curl -s -o /dev/null -w '%{http_code}' --max-time 3 http://127.0.0.1:8088/$s/health)"
done                           # 200 for all six
just stats                     # memory; exit 1 on any OOM kill, WARN above 80 %
```

- `just health` prints `SKIP` for Loki and Alloy; they have no check in that recipe.
- Web: `http://127.0.0.1:8088/`. `just seed` creates the two lab accounts and the sample jobs.
- End-to-end test: `just demo` must finish with `demo: OK`. It creates a job and an application under the seed accounts; it creates no users.

## 5. Shutdown

The order matters:

```bash
just services-down             # services, nginx and notifications-b
just down                      # infrastructure; keeps the volumes
```

`just down` alone does not stop the service containers, which then keep running without the emulator. The emulator keeps no state: stopping it loses queues and inboxes.

## 6. Hybrid mode (development)

Services run on the Mac and infrastructure runs in Docker. Use one mode at a time: both occupy ports 8081 to 8086.

```bash
just services-down             # if container mode was up (frees 8081 to 8086)
just up
just aws-up
just auth-run                  # one terminal per service
just users-run
just jobs-run
just applications-run
just search-run
just notifications-run
```

- Each `<svc>-run` checks its requirements and names any missing command.
- After each `just aws-ca`, restart the hybrid services that use the emulator.
- Logs from hybrid services do not reach Loki.
- Test token: `just dev-token $(uuidgen)` (optional role: `recruiter`).

## 7. Incident diagnosis

First step, always: `colima list`, `docker ps -a`, `just services-ps`, and `docker logs --since 10m training-<svc>-1`.

| Symptom | Probable cause | Action |
|---|---|---|
| Docker not responding | Colima stopped | `brew services start colima`, then section 3 |
| Notifications in `restarting` or `unhealthy`, `CERTIFICATE_VERIFY_FAILED`, 8086 not responding | Old CA: the emulator was recreated or restarted | `just services-up` (restarting only the container does not help) |
| Hybrid: TLS errors against 9297 | Old CA | `just aws-ca`, then restart the service |
| Gateway 502 | Upstream not listening | `lsof -nP -iTCP:<port> -sTCP:LISTEN`; service logs |
| `just demo` fails with `job not found` | Consumers without partitions after startup | Wait, then check `just lag` |
| Container exits with code 137 | OOM | `docker inspect <c> --format '{{.State.OOMKilled}}'`; `colima list` should show 6GiB |
| Notifications still 503 after a Postgres outage | Known limitation: does not recover on its own | `just services-up` |
| Auth fails with `failed to resolve host postgres` | Postgres just came back | Wait for the service to reconnect; if it does not, `just services-up` |
| `FATAL: sorry, too many clients already` | `max_connections=30` on Postgres | Close `psql` sessions or extra instances |
| Ports 8081 to 8086 busy | Both modes at once | Stop one mode: `just services-down` for container mode |
| `FAIL aws-emulator` in `just health` | Emulator stopped | `just aws-up`, and in container mode `just services-up` |
| With scaling active, some requests to Notifications return 502 | `split_clients` has no failover | `just scale-down` |
| Web: tabs that do not load, or `Too many open tabs` | Browser limit of 6 HTTP/1.1 connections per origin and 5 streams | Close tabs |
| Web returns 404 or empty | `web/dist` missing | `just web-build && just web-up` |
| SLO panels show `No data` | No 5xx responses (the ratio has no series) | Expected |
| `just init` says `run just nuke` | Volumes with old passwords and no `.env` | Stop. `nuke` deletes the data; run it only when losing the data is intended |
| Mac came back from sleep and nothing responds | VM in a bad state | Restart the VM (section 2, Colima), then section 3 |
| Colima stops on its own | See below | |

**Colima stopping:** check the last line of `~/.colima/_lima/colima/ha.stderr.log`, `launchctl print gui/$(id -u)/sh.brew.colima`, `sysctl vm.swapusage` and, after starting, `colima ssh -- journalctl -b -1`. Infrastructure containers have no restart policy and do not restart on their own; the service containers use `unless-stopped`.

### Stopping a single service

`docker compose stop <svc>` responds `no such service` because it does not load `compose.services.yaml`. Working form:

```bash
just _svc-compose --profile core --profile events --profile obs --profile aws --profile services stop users
just _svc-compose --profile core --profile events --profile obs --profile aws --profile services up -d --wait users
```

## 8. Initial installation (new machine or new volumes)

VM memory: use **6 GiB**. The VM settings live in the Colima config (`~/.colima/default/colima.yaml`) and match the `colima start` command below.

```bash
brew install colima docker docker-compose just jq kcat node
```

`~/.docker/config.json` needs `"cliPluginsExtraDirs": ["/opt/homebrew/lib/docker/cli-plugins"]`. Node 22 or later is needed for `just web-build`. For tests and hybrid mode you also need Go, `uv` and a JDK.

Create the VM once and leave it as a service (run in a terminal):

```bash
colima start --vm-type vz --mount-type virtiofs --cpu 4 --memory 6 --disk 40 --mount "$PWD"
colima stop
brew services start colima
docker context use colima
docker info >/dev/null && echo docker ok
```

Prepare the project:

```bash
just init && just up && just topics-init && just health
for s in auth users jobs applications search; do just db-role $s; done
just jwt-dev-keys
just aws-up
just services-env
just services-build
just web-build                 # before services-up: nginx mounts web/dist
just services-up
just seed                      # two lab accounts and the sample jobs; idempotent
```

`just db-role <svc>` resets the role's password. If you repeat it, afterwards run `just services-env && just services-up`.

## 9. Common tasks

### Deploy a change

```bash
just services-build jobs && just services-up     # one service
just web-build && just web-up                    # web
```

After changing `.env.host`: `just services-env && just services-up`.

### Tests

| Area | Unit and integration | Against real Kafka or AWS |
|---|---|---|
| Auth | `just auth-test` | |
| Users | `just users-test` | `just users-test-integration`, `just users-test-kafka` |
| Jobs | `just jobs-test` | `just jobs-test-integration`, `just jobs-test-kafka` |
| Applications | `just applications-test` | `just applications-test-integration`, `just applications-test-kafka` |
| Search | `just search-test` | `just search-test-integration`, `just search-test-kafka` |
| Notifications | `just notifications-test` | `just notifications-test-integration` |
| Web | `just web-test`, `just web-lint` | `just web-check` (needs the stack and the seed) |

`just test-integration` runs the six integration suites two at a time. Every integration suite and `just services-build` start with `just preflight`: it fails below 10 GB (build) or 3 GB (test) of free Docker disk, or 1 GB of available memory, and only warns about CPU load. `PREFLIGHT_MIN_DISK_MB` and `PREFLIGHT_MIN_MEM_MB` change the limits.

Integration tests start Testcontainers, which publish ports on `0.0.0.0`: do not check port exposure while they run.

### Data and Kafka

```bash
just sql jobs "select count(*) from jobs"
just psql jobs
just valkey ping
just lag <group>
just topics-init                  # creates any missing topics
just demo-clean                   # dry run: counts the demo rows
```

`just demo-clean apply` deletes; review the dry run first. It removes only the rows of the old demo accounts (matched by their e-mail pattern, `demo-`/`recruiter-`/`candidate-` plus 12 hex) and the Search rows marked `zq` or with company `Demo Company`. It does **not** remove the seed accounts, nor the jobs and applications that the demos and `web-sse-check` create under them. Do not run `apply` to clean up seed-account data; deciding what `demo-clean` should remove is a future plan's job.

The Search index can only be rebuilt from the topic `jobs.events`, which keeps messages for the broker's retention (Kafka default 7 days; `just topics-init` sets no override). A rebuild requires resetting the consumer offsets **and** truncating `processed_events`. It deletes data; run it only when losing that data is intended.

### Simulated scaling (container mode only)

```bash
just scale-up          # second Notifications instance
just scale-check       # five OK lines
just scale-down
```

Logs of the second instance: `docker logs training-notifications-b-1` (not shipped to Loki). After `just aws-up`: `just services-up`, then `just scale-up`.

### Observability

| What | Where |
|---|---|
| Traces | Jaeger `http://127.0.0.1:16686`; test with `just smoke-traces` |
| RED and SLO metrics | Grafana `http://127.0.0.1:3000`, dashboard `red` (Jobs and Applications) |
| `ServiceErrorBudgetBurn` alert | `http://127.0.0.1:9090/alerts`. There is no notification channel. Fires when more than 5 % of requests return 5xx for 1 minute |
| Logs | Grafana, dashboard `logs`; LogQL `{service="jobs"}` or `{service=~".+"} \|= "<trace_id>"` |
| Kafka | `just ui` |

Loki keeps 24 h of logs and loses them when its container is recreated. Prometheus keeps 6 h of data. Loki's `/ready` can answer 503 for a short time after start, even when queries already work: check with a query.

## 10. If the repository moves

1. `just services-down && just down`
2. Update `mounts:` in `~/.colima/default/colima.yaml`.
3. Restart the VM (section 2, Colima).
4. `just init` (regenerates `.env.host`, including the `AWS_CA_BUNDLE` path, and keeps the database URLs).
5. `uv sync --frozen --reinstall` in `services/auth` and `services/notifications`.
6. `just up && just aws-up && just services-env && just services-up && just demo` (`just demo` creates a job and an application, no users).

## 11. Known limits

- One Kafka broker: ISR and leader election cannot be shown.
- Valkey, the AWS emulator and Jaeger do not persist.
- Nginx does not validate JWT; each service does.
- The threat model is a single-user Mac. Do not put PII or secrets in spans.
