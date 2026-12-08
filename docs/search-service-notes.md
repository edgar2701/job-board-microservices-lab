# Search service notes

Search is not part of the `just demo` flow: `just demo` ends `demo: OK` without it.

## Run, test, demo
- Setup, new machine: `just init`, `just up`, `just topics-init`, `just db-role search`, `just jwt-dev-keys` (role `search_svc`, database `search`, pool at most 4). Contract: `docs/service-contract.md`.
- Run (hybrid): `just search-run` listens on `127.0.0.1:8085`, traces go to Jaeger as service `search`, the consumer reads `jobs.events` (group `search.jobs`). Hybrid also needs Auth and Jobs running (`just auth-run`, `just jobs-run`).
- Run (container): `just services-env`, `just services-build search`, `just services-up`; container `training-search-1`, published on `127.0.0.1:8085` only, `mem_limit: 64m`, `BIND_ADDRESS` `0.0.0.0` inside the container.
- Test: `just search-test` (no containers, unit and HTTP tests); `just search-test-integration` (Postgres through Testcontainers); `just search-test-kafka` (runs `go test -v` so that a skipped broker test is visible; the broker tests use unique topics `search.it.<random>` and `.dlq`, deleted at the end).
- Demo: `just search-demo` logs in with the seed recruiter and seed candidate (run `just seed` first; no user is created; passwords are never printed), the recruiter creates a job whose title carries a marker word `zq<hex12>`, and the search finds it through the gateway for both roles. A request without token gets 401, `q=` gets 400, and after the recruiter closes the job the search comes back empty. It ends `search-demo: OK`.
- `just search-demo` goes through the nginx gateway on `127.0.0.1:8088`. `just up` does NOT start nginx: start it with `docker compose --profile gateway up -d`.

## Endpoints (root paths; the gateway strips `/search/`)
- `GET /?q=&location=&limit=&offset=` needs a valid RS256 token of either role. `q` is required, 1 to 200 characters after trimming; `location` is optional, at most 120; both must be valid UTF-8 without control characters. `limit` 1 to 50 (default 20), `offset` 0 to 1000 (default 0). Anything else is 400 `application/problem+json` before any SQL. 200 `{"items":[{"id","title","company","location","created_at","score"}],"limit":N,"offset":N}`: open jobs only, ordered by `ts_rank_cd`, then `created_at`, then `id`. 401 without a valid token; 503 problem+json when the pool or the database fails.
- `GET /health` is open: 200 or 503. The ping is bounded to 2 s. It also answers 503 when the consumer loop is not alive. It does not ping Kafka.
- Bodies over 64 KB are 413 before authentication (the cap applies to a declared `Content-Length`).

## Design
- Index source: only `jobs.events`, types `job.created` and `job.closed`. Any other type is skipped and acknowledged before the key check. The consumer starts at the beginning of the topic, so a replay rebuilds the index from what the topic still keeps. The topic uses `cleanup.policy=delete` with `retention.ms=604800000` (7 days on the dev broker; the repo does not set it). Replay is complete only inside that window.
- Business rule: `job.created` never reopens a closed job; `job.closed` wins over any earlier state (`ON CONFLICT (id) DO UPDATE ... WHERE search_jobs.status <> 'closed' OR EXCLUDED.status = 'closed'`).
- Schema (`migrations/V1__search.sql`): `search_jobs` with a generated `tsvector` (title A, company B, location C, description D, English configuration) and GIN index `search_jobs_tsv_idx`; `processed_events(event_id, consumer)` as idempotency markers. The migration takes advisory lock `(7006, 0)`.
- Copy, do not extract: `auth`, `httpx`, `db`, `telemetry`, `testdb` and the config loader are copies of Jobs' packages. The relay, the outbox and `internal/jobs` are not copied.
- Consumer (franz-go): consumer group `search.jobs`, starts at the beginning, auto-commit disabled, rebalance blocked during poll. The offset is committed only after the Postgres transaction commits. An outage longer than the 60 s rebalance timeout evicts the member; the partition is then reassigned from the last commit, which is safe because nothing uncommitted was recorded.
- Failure policy: a shutdown never retries, goes to the DLQ or commits. Outage errors (connection, `08xxx`, `57P01`-`57P03`, `53300`, pool acquire deadline) retry without moving the offset, 1 s doubling to 30 s. Poison goes to `jobs.events.dlq` at once with `x-attempts` `1`. Other record errors retry 3 times (200 ms, 1 s, 5 s), then the DLQ with `x-attempts` `4`. The DLQ record keeps the original key and value bytes and exactly five headers (`x-original-topic`, `x-original-partition`, `x-original-offset`, `x-error`, `x-attempts`), plus `traceparent` when the record had one.
- Poison table: envelope (UTF-8, one JSON object, only whitespace after it, the six fields, canonical ids, `version` 1, RFC 3339 UTC `occurred_at`, `trace_id` null or 32 hex, key equal to `data.id`) and data (`owner_id`, field lengths, `status` open or closed, RFC 3339 dates).
- Footprint: `mem_limit: 64m`; pool at most 4 connections.
- Tracing: the access log line carries `trace_id`, `span_id`, `request_id`, `method`, `path`, `status` and `duration_ms` at the top level. The span records `url.path`, not `url.query` (otelhttp default), so the search term does not appear in traces.
- Out of scope: `/metrics`, a Collector, `search.events`, highlights, fuzzy matching, languages other than English, a UI, a backfill from the Jobs database.

## Known limitations
- Replay completeness: a replay is complete only inside the retention window of `jobs.events` (7 days on the dev broker, see Design). `cleanup.policy=compact` or longer retention is not configured.
- Rebuilding the index needs both the group offsets reset AND `TRUNCATE processed_events`. If only the offsets are reset, every event is a duplicate and the index stays empty.
- A replay re-creates the index rows of every event still in the topic, including rows that were removed from Jobs by other means.
- `processed_events` rows of events whose outbox row no longer exists cannot be linked to a user, so cleanup scripts leave them. They are idempotency markers; a replay re-creates them.
- `demo-clean` deletes any Search row whose company is exactly `Demo Company`, even when no demo user owns it. A real job from a company with that exact name would be removed too.
- Offset pagination: deep pages cost more and can skip or repeat rows when the index changes between calls. Jobs uses keyset pagination for this reason.
- English stemming only (`'english'` configuration); no other languages, no highlights.
- Per-record deadline: none is set, so the pool-acquire deadline only classifies an error when the context carries one (none does today). A database that accepts connections but never answers blocks the partition without a log line.
- The 64 KB cap is enforced only for a declared `Content-Length`.
- A dead broker leaves a warning in the log about every 5 s. `/health` stays 200 while the database answers, because it does not ping Kafka.
- A Postgres outage longer than the 60 s rebalance timeout evicts the consumer; the partition is reassigned from the last commit (see Design).
