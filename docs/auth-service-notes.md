# Auth service notes

## Run and test

- Setup: `just db-role auth && just jwt-dev-keys` (role `auth_svc`; the shared key pair is in `.state/jwt`).
- Run: `just auth-run` (`127.0.0.1:8081`, JSON logs, traces to Jaeger as service `auth`).
- Test: `just auth-test` (default tier: no Docker, no running service). `just auth-test-integration` runs the integration tier (Testcontainers Postgres; needs Docker).

## Demo

`just auth-demo` needs `just auth-run` and `just users-run` to be running, and the seed accounts: `just seed` (containers) or `just auth-provision` (hybrid). It logs in as `seed-recruiter@example.com`, creates the Users profile (201, or 409 when it exists) and reads it back by the token's `sub`. It prints each status and never prints a password. It creates no users.

## Accounts: no registration

Nobody can create a user. There are exactly two accounts: `seed-recruiter@example.com` (role `recruiter`) and `seed-candidate@example.com` (role `candidate`). `auth.provision` creates them or updates their password; running it again keeps the same user ids. The password is `SEED_PASSWORD` (default: the published dummy `seed-lab-password-1`) and reaches the process on stdin only. `just seed` runs it inside the auth container; `just auth-provision` runs it in hybrid mode.

## Endpoints (root paths; the gateway strips `/auth/`)

- `POST /register` answers 404: the route does not exist.
- `POST /login` `{email, password}` → 200 `{access_token, token_type, expires_in: 3600}`; 401 with one body for unknown email and wrong password; 429 with `Retry-After` once an email has 5 attempts from one client IP within 15 minutes.
- `GET /health` → 200 `{"status":"up"}` or 503 `{"status":"down"}` (ping bounded to 2 s).

## Login throttle

- Every login attempt counts, successful or not. The counter is per (email, client IP) and its window starts at the first attempt.
- A successful login clears the counter.
- The throttle is checked before any database or password-hash work.
- Client IP is the direct TCP peer address. `X-Forwarded-For` is not read.

## Token

RS256, signed with `.state/jwt/private.pem`. Claims: `iss=job-board-auth`, `aud=job-board`, `sub` (canonical lowercase UUID), `role` (`candidate` or `recruiter`), `iat`, `exp = iat + 3600`, `jti`. Users verifies it with `.state/jwt/public.pem` (`just users-run`).

## Limits

- Behind the gateway every client shares nginx's address, so in practice the login throttle is per email.
- Valkey errors fail open: login still works and a WARN is logged. Availability is preferred over lockout.
- Unknown email and wrong password return the same 401, and both perform one password-hash check.
- No refresh tokens, no logout or revocation (a token lives one hour), no JWKS or `kid`, no events published by Auth.
- A key change needs a restart of Auth and Users.
- Auth does not create the Users profile; the client calls Users `POST /` with the token.
