# Web app

The React single-page app in `web/` is served by the Nginx gateway at `http://127.0.0.1:8088/`, on the same origin as the API.

## Build, run and seed

```
just services-up     # stack and gateway; run just web-build first on a fresh clone (the nginx mount needs web/dist)
just web-build       # npm ci && npm run build in web/
just web-up          # recreates only nginx so it picks up web/dist and the template
just seed            # two accounts and 12 jobs; idempotent
open http://127.0.0.1:8088/
```

`just web-dev` starts the Vite dev server on `127.0.0.1:5173`, proxying to the gateway at `127.0.0.1:8088`.

Seed accounts: `seed-recruiter@example.com` and `seed-candidate@example.com`, the only two accounts (`just seed` provisions them with `auth.provision`; nothing registers users). Their password defaults to the published dummy `seed-lab-password-1`; set `SEED_PASSWORD` (8 to 128 characters) to override it. Local lab only. `just demo-clean` does not delete them.

## Recipes

| Recipe | What it does | Writes rows |
|---|---|---|
| `web-build` | `npm ci` and build into `web/dist` | no |
| `web-dev` | Vite dev server | no |
| `web-test` | Vitest | no |
| `web-lint` | ESLint | no |
| `web-up` | recreates nginx | no |
| `web-check` | `scripts/web-check.sh`; runs `npm run build`, which rewrites `web/dist`; a missing seed fails and asks for `just seed` | no |
| `seed` | `scripts/seed.sh`, through the gateway | seed rows |
| `web-sse-check` | live notification-stream flow through the gateway; logs in with the seed accounts (run `just seed` first) and creates no users | jobs, applications (under the seed accounts) |

`just demo-clean apply` does not remove the jobs and applications of `web-sse-check`: they stay under the seed accounts. It only removes their Search rows (marker `zq`). Do not run `apply` to clean up seed-account data (see `docs/runbook.md`).

## Stack

- React 19, TypeScript in strict mode, Vite. Exact versions are pinned in `web/package.json` (for example react 19.3.1, typescript 6.0.3, vite 8.4.0, vitest 5.1.2, eslint 9.39.5) with a committed lockfile.
- Node 22 or later (`engines.node >= 22`). `web/.npmrc` sets `ignore-scripts=true`.
- ESLint forbids the `style` prop (`react/forbid-dom-props` in `web/eslint.config.js`).

## Security headers and routing

The gateway template (`config/nginx/templates/default.conf.template`) serves `web/dist` read-only at `location /` with no SPA fallback. The app's responses carry:

- `Content-Security-Policy`: `default-src 'none'`; scripts and styles from `'self'` only; `connect-src 'self'`; `frame-ancestors 'none'`; `form-action 'none'`.
- `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, `Cache-Control: no-cache`.

The app has no inline scripts or inline styles. Job titles and other API values render as plain text.

## Session

The access token is kept in `sessionStorage` under `jb.token`. A 401 from any request ends the session once. The session also ends when the token reaches its `exp` claim.

## Features

- Login (there is no registration; the two seed accounts come from `just seed`); jobs list with search and job detail; candidates apply to and withdraw from jobs.
- Recruiters act on applications from the notification inbox. An `application.submitted` item opens the review by application ID, where the recruiter accepts or rejects it.
- Recruiter review shows the job title (`GET /jobs/{job_id}`) and the applicant's public profile (`GET /users/{candidate_id}`: display name and bio; no email). A 404 on the profile shows "No profile for this applicant yet."; other failures show a failed-lookup line. Neither lookup blocks Accept or Reject. A late answer for a previous application is ignored.
- There is no applicant list for a job and no list of all applications for recruiters: `GET /applications/` is candidate-only, and `GET /applications/{id}` is the only recruiter read.
- The inbox shows an unread count and toasts for new notifications.
- Actor names come from the Users profile. Without a profile the notification reads "Someone". Seed accounts get profiles through `just seed`.

## Notification stream client

- Request: `GET /notifications/stream` with `Authorization: Bearer` and `Accept: text/event-stream`. `Last-Event-ID` is sent only after a frame with a valid notification ID.
- Frames: `id`, `event: notification`, `data: <json>`, and `event: state` (no `id`, not stored, not replayed; carries `kind`, `application_id`, `job_id` and `status`). `: ping` comments are heartbeats. Other events and invalid JSON are ignored without closing the stream.
- Dedupe: the client remembers the last 500 delivered IDs; the reducer merges notifications by ID.
- Reconnect: exponential backoff from `BACKOFF_START_MS` (1000) doubling to `BACKOFF_CAP_MS` (30000), with jitter. The backoff resets after `STABLE_AFTER_MS` (10000) of a stream that stays open. `IDLE_TIMEOUT_MS` (45000) without any bytes aborts the stream. A 429 waits `TOO_MANY_RETRY_MS` (30000). A 400 drops `Last-Event-ID`. A 401 or an expired token ends the session.
- Inbox reload: when the status returns to `live` after `reconnecting`, `offline` or `too-many-streams`, the first page (20 items) is requested again, because a stream that received no frame has no `Last-Event-ID`. The first time the stream becomes `live` in a session also triggers a full reload of applications.
- Reload rules (T3): external triggers (state signal from another tab or role, D2 counter, reconnect, first time in `live`) use `reload()`: if a reload is in flight, mark pending and launch one more when it finishes. Own actions (Apply, Withdraw with success) use `reloadNow()`: invalidate any in-flight reload and launch immediately. A state signal is `event: state` (no `id`, no replay); own actions can produce two `GET`s in a row (`reloadNow()` plus the state signal the same tab also receives).
- Reload failure (D4): an external reload that fails is retried once; if the retry also fails, the list keeps its rows and shows a discreet "No sincronizada" notice (`role="status"`) until a later reload succeeds (the next own action, the next reconnection or a page reload). Own-action failures show their error in `role="alert"`. Recovery is by reload; dropped connections and reconnection timing are not covered by automated tests.
- Apply button label (D3): after an own Apply, or a 409 "already applied", the label follows the application's status in the list: "Application sent" while it is `submitted` (or when there is no application), otherwise the status label (`Application withdrawn`, `Already applied: accepted`, `Already applied: rejected`). A change made elsewhere shows on the open detail.
- Badge labels: `Connecting`, `Live`, `Reconnecting`, `Offline`, `Too many tabs open`.
- The server allows 5 open streams per user per Notifications instance (`MAX_STREAMS_PER_USER` in `services/notifications/src/notifications/sse.py`); a sixth gets 429.

## Checks

- `just web-check` covers the gateway: index, headers, assets, route prefixes, path handling, seed data, search, demo cleanup, and lint.
- `just web-sse-check` covers the stream end to end through the gateway: login with the seed accounts, applications, notification delivery, `Last-Event-ID` replay, 401 and 400 responses, the 5-stream cap on one instance, and marking notifications read. The two-instance step needs `just scale-up`; the per-instance cap is then not checked.
- The browser client's own backoff, watchdog and expiry are covered by unit tests in `web/test/`, not by the end-to-end script.

## Known limitations

- A browser allows 6 HTTP/1.1 connections per origin. Six open streams use all of them, so other requests stall, including requests from another tab. Closing streams in hidden tabs is the workaround.
- After `jb.token` is removed, an open stream keeps the token in memory until another request receives a 401.
- Search results have no total count.
- The app has no UI to publish jobs; the recruiter sees the job list.
- Events with an ID lower than the last one received are not replayed.
- Background tabs throttle timers, which delays the client's reconnect and idle checks.
- The token is in `sessionStorage`, so any script running on the origin can read it.
