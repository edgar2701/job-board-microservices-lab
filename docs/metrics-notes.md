# Metrics notes

What is exposed, how it is scraped, and what is deliberately left out.

## Endpoints

- Jobs (Go): `GET /metrics` on `127.0.0.1:8083`, Prometheus text, no token.
- Applications (Java): `GET /metrics` on `127.0.0.1:8084`, Prometheus text, no token.
- Prometheus: `127.0.0.1:9090` (compose service `prometheus`, profile `obs`, image `prom/prometheus:v3.16.0`, retention 6 h). Data lives in the container layer, not on tmpfs.
- Grafana: `127.0.0.1:3000` (compose service `grafana`, profile `obs`, image `grafana/grafana-oss:13.0.2`). Anonymous access with the Viewer role (read only). The admin password is `GRAFANA_ADMIN_PASSWORD` in `.env`, written by `just init`; the login form is disabled, so it is used through the API with basic auth only. Local lab only.
- The gateway answers 404 for any path ending in `/metrics`, with or without a trailing slash (`config/nginx/templates/default.conf.template`). Prometheus scrapes the services through their published loopback ports (`host.docker.internal:8083` and `:8084`), never through the gateway.

## Names and labels (RED)

- Jobs: `http_server_requests_total{method, route, status}` and `http_server_request_duration_seconds_bucket{method, route}` (buckets 5 ms to 5 s).
  - `route` is the mux pattern (for example `GET /{id}`), or `UNMATCHED` for paths that match no route.
- Applications (Micrometer defaults): `http_server_requests_seconds_count|sum|bucket{method, uri, status, outcome, ...}`. Percentile histograms are enabled for `http.server.requests`.
  - `uri` is the route template (for example `/{id}/decision`).
- `/health` and `/metrics` are not counted in either service.

Cardinality rule: no label holds an id, a raw path or a query string. Unmatched paths add a bounded number of series; in Jobs that is one `UNMATCHED` series per method and status.

## Prometheus scrape

- Two jobs, one target each: `jobs` (`host.docker.internal:8083`) and `applications` (`host.docker.internal:8084`), `scrape_interval: 15s` (`config/prometheus/prometheus.yml`).
- One target serves both run modes. Hybrid services bind the Mac's `127.0.0.1`; container mode publishes the same port on `127.0.0.1`. A container reaches the Mac port through `host.docker.internal`. There is no `mode` label, so a service is never counted twice.
- `up == 0` means the service is not running in either mode.

## Grafana dashboard

- Provisioned from files: datasource `config/grafana/provisioning/datasources/prometheus.yml` (uid `prometheus`, default), provider `config/grafana/provisioning/dashboards/provider.yml`, dashboard `config/grafana/dashboards/red.json`.
- Dashboard "Jobs and Applications RED", uid `red`, no variables. Three rows. Jobs and Applications each have four panels (request rate, 5xx error ratio, p95 latency, `up`); the SLO row has three (two stat panels for the 5xx ratio and a table of firing `ALERTS`).
- The error ratio has no data when there are no 5xx requests (the division has no series).
- p95 has no point for routes with no samples in the window (the series is absent, not `NaN`).

## Failure behavior

- Prometheus and Grafana are independent of the services: stopping them does not affect the five services.
- Services stopped: Prometheus reports them `down` (`up == 0`).

## Not included

- Grafana alerting and any notification channel (the SLO rule exists; see below).
- An OpenTelemetry Collector and metrics for Users, Auth and Notifications. Logs are shipped with Loki and Alloy; see `docs/logging-notes.md`.
- Persistence: Prometheus data (container layer) and Grafana state (tmpfs) are lost when the containers are recreated.

## Limits

- Limits (`compose.yaml`): Prometheus 256m, Grafana 512m (raised from 384m on 2026-12-09: it was OOM-killed at 384m while building its in-memory search index).
- Grafana's admin password is `GRAFANA_ADMIN_PASSWORD` from `.env` (not the default `admin`), and anonymous access is Viewer only. The port is bound to loopback; it still needs the admin password before it is ever published beyond loopback.
- Prometheus runs without tmpfs for `/prometheus`: a tmpfs counts the preallocated TSDB chunk segments written at block compaction against the container's memory limit.

## SLO and burn alert

- Objective: for Jobs and Applications, 99 percent of requests answer without a 5xx, measured over a 5 minute window (error budget 1 percent). `/health` and `/metrics` are not counted.
- Recording rule `service:http_error_ratio:rate5m` (group `slo`, `interval: 15s`, file `config/prometheus/rules/slo.yml`, loaded through `rule_files: ["/etc/prometheus/rules/slo.yml"]`). The labels `service="jobs"` and `service="applications"` are static.
- Alert `ServiceErrorBudgetBurn`: ratio above 0.05 for 1 minute, `severity: page`. That is a burn rate of 5 against the 1 percent budget.
- No notification channel (no Alertmanager). Read the state at `http://127.0.0.1:9090/alerts` or the `ALERTS` series. The ratio is absent when there are no 5xx series, and the alert does not fire on missing data.
- Rule test: `config/prometheus/slo_test.yml` (`promtool test rules`, with the config directory mounted at `/p`).
