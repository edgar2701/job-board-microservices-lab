# Logging notes

The JSON logs of the five services (auth, users, jobs, applications, notifications) are shipped to Loki and searched in Grafana. A log line's `trace_id` links to its Jaeger trace.

## Components

- Loki `grafana/loki:3.7.10`, profile `obs`, single binary, port `127.0.0.1:3100`. Config: `config/loki/loki.yml`.
- Alloy `grafana/alloy:v1.22.0`, profile `obs`, publishes no port. Config: `config/alloy/config.alloy`.
- Grafana data sources, provisioned from files: `loki` (uid `loki`, `config/grafana/provisioning/datasources/loki.yml`) and `jaeger` (uid `jaeger`, `config/grafana/provisioning/datasources/jaeger.yml`). Dashboard `logs` (uid `logs`): `config/grafana/dashboards/logs.json`.

## How it works

- Alloy reads the Docker API (`discovery.docker`, refresh 5 s) and keeps only containers of the compose project `training` whose compose service is one of the five. The one label kept is `service`, the compose service name. `trace_id` and `level` stay inside the JSON line, which keeps label cardinality low.
- Retention is 24 h (`limits_config.retention_period` in `config/loki/loki.yml`). Data sits in the container layer, not on tmpfs. Recreating the Loki container deletes its data.
- Grafana's `loki` data source has a derived field `trace_id` (regex `"trace_id": ?"(\w+)"`) linked to the `jaeger` data source. In provisioning files a literal `${` is written `$${` because Grafana expands environment variables; without the escape the link is empty.

## How to query

- All lines of one service: `{service="jobs"}` (in Grafana Explore, or the `logs` dashboard; its `service` variable is multi-value with All).
- ERROR lines: `{service=~"$service"} |~ "\"level(name)?\": ?\"ERROR\""`. The filter matches both formats used by the services.
- One trace: take a `trace_id` from a line and filter `{service=~".+"} |= "<trace_id>"`, or click the `trace_id` link in Grafana (opens Jaeger).
- HTTP, for scripts: `curl -sG http://127.0.0.1:3100/loki/api/v1/query_range --data-urlencode 'query={service="jobs"}' --data-urlencode 'limit=5'`.

## Limits

- Hybrid mode: services run on the Mac (`just <svc>-run`) are not shipped to Loki. Only container mode (`just services-up`) produces lines in Loki.
- Loki's `/ready` can answer 503 for a short time after start while its ring warms up. The Loki image has no shell, wget or curl, so the container has no healthcheck and `docker compose up --wait` does not wait for it. Check readiness from the host: `curl -sf http://127.0.0.1:3100/ready`.
- Alloy's healthcheck runs bash `/dev/tcp` against its own HTTP port `127.0.0.1:12345` inside the container.
- Recreating Loki deletes its data. Delivery of lines written while Loki or Alloy is down is not verified.

## Socket note (read this)

Alloy mounts `/var/run/docker.sock` with `:ro`. **That does not make the Docker API read-only.** A `:ro` bind mount only stops writes to the socket file itself; any client on the socket can still create, start and remove containers. Treat Alloy with the same trust as the Ryuk container of Testcontainers, which also mounts the socket. The socket path is the one inside the Colima VM.
