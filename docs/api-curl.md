# Training API with curl

Each block is an independent curl command that goes through the nginx gateway. The gateway strips the service prefix (`$BASE/jobs/` reaches the Jobs service as `/`).

Set the variables once per shell. Every block below uses them:

```bash
export BASE=http://127.0.0.1:8088
export TOKEN=REPLACE_TOKEN   # replaced by the login in section 1
```

Tokens last 3600 seconds. When one expires, log in again.

## Postman

To import a block into Postman, use **Import → Raw text**. Create an environment with two variables:

| Variable | Initial value |
|---|---|
| `base` | `http://127.0.0.1:8088` |
| `token` | empty; paste it after logging in |

Then replace `$BASE` with `{{base}}` and `$TOKEN` with `{{token}}` in the pasted block.

## Warnings

- `POST`, `PATCH` and `DELETE` requests **write data** (users, jobs, applications).
- The seed accounts (`seed-recruiter@example.com`, `seed-candidate@example.com`) exist after seeding. Registering them again returns **409**.
- After 5 login attempts for the same email and client IP within 15 minutes, `/auth/login` returns **429** with `Retry-After`. Every attempt counts, including correct ones.
- The `REPLACE_*` fields are placeholders: change them before sending.
- The seed accounts use the documented lab default password `seed-lab-password-1`. It applies only to a local development setup; do not reuse it elsewhere.

## 1. Auth: registration, login and token

Register a new account (once per email; `role` is `candidate` or `recruiter` and cannot be changed afterwards):

```bash
curl -X POST "$BASE/auth/register" \
  -H 'Content-Type: application/json' \
  -d '{"email": "REPLACE_EMAIL", "password": "REPLACE_PASSWORD", "role": "recruiter"}'
```

Response `201`: `{"id", "email", "role"}`.

Log in and store the token in `TOKEN` (the seed recruiter is shown; use `seed-candidate@example.com` for a candidate token):

```bash
export TOKEN=$(curl -s -X POST "$BASE/auth/login" \
  -H 'Content-Type: application/json' \
  -d '{"email": "seed-recruiter@example.com", "password": "seed-lab-password-1"}' | jq -r .access_token)
```

Response `200`: `{"access_token": "...", "token_type": "Bearer", "expires_in": 3600}`. Without `jq`, run the same command without the pipe and copy `access_token` by hand.

Service health (no token):

```bash
curl -X GET "$BASE/auth/health"
```

## 2. Jobs

List open jobs (paginated with `cursor`):

```bash
curl -X GET "$BASE/jobs/?limit=10" \
  -H "Authorization: Bearer $TOKEN"
```

Read a job (open or closed):

```bash
curl -X GET "$BASE/jobs/REPLACE_JOB_ID" \
  -H "Authorization: Bearer $TOKEN"
```

Create a job. **Requires a recruiter token**; a candidate receives `403`:

```bash
curl -X POST "$BASE/jobs/" \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"title": "REPLACE_TITLE", "description": "REPLACE_DESCRIPTION", "company": "REPLACE_COMPANY", "location": "REPLACE_LOCATION"}'
```

Response `201` with the created job.

Close a job (only the owning recruiter; any other owner receives `403`):

```bash
curl -X POST "$BASE/jobs/REPLACE_JOB_ID/close" \
  -H "Authorization: Bearer $TOKEN"
```

## 3. Applications

Apply to a job. **Requires a candidate token**:

- `201` if created.
- `409` if you already applied to that job (even if you withdrew the application) or if the job is closed.
- `404` if the job does not exist.

```bash
curl -X POST "$BASE/applications/" \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"job_id": "REPLACE_JOB_ID"}'
```

List my applications (candidate, newest first):

```bash
curl -X GET "$BASE/applications/?limit=20" \
  -H "Authorization: Bearer $TOKEN"
```

Read an application (visible to the candidate or to the job's recruiter; others receive `404`):

```bash
curl -X GET "$BASE/applications/REPLACE_APPLICATION_ID" \
  -H "Authorization: Bearer $TOKEN"
```

Withdraw an application (candidate only). **It is final**: `withdrawn` does not go back to `submitted`, and you cannot apply again to that same job:

```bash
curl -X POST "$BASE/applications/REPLACE_APPLICATION_ID/withdraw" \
  -H "Authorization: Bearer $TOKEN"
```

Decide on an application (only the owning recruiter of the job; only from `submitted`):

```bash
curl -X POST "$BASE/applications/REPLACE_APPLICATION_ID/decision" \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"decision": "accepted"}'
```

`decision` accepts `accepted` or `rejected`.

## 4. Search

Searches open jobs. Accepts a token from either role. `q` is required (1 to 200 characters):

```bash
curl -X GET "$BASE/search/?q=kotlin&limit=20&offset=0" \
  -H "Authorization: Bearer $TOKEN"
```

Optional parameters: `location` (up to 120 characters). `limit` goes from 1 to 50 and `offset` from 0 to 1000.

## 5. Notifications

User's inbox:

```bash
curl -X GET "$BASE/notifications/?limit=20" \
  -H "Authorization: Bearer $TOKEN"
```

Mark a notification as read:

```bash
curl -X POST "$BASE/notifications/REPLACE_NOTIFICATION_ID/read" \
  -H "Authorization: Bearer $TOKEN"
```

The live stream (`GET /notifications/stream`, Server-Sent Events) is not suitable for Postman. Use `curl -N` in a terminal:

```bash
curl -N "$BASE/notifications/stream" \
  -H "Authorization: Bearer $TOKEN"
```

## Full test flow

1. Recruiter login → `TOKEN`.
2. `POST /jobs/` → note the job's `id`.
3. Candidate login → `TOKEN`.
4. `GET /search/?q=...` or `GET /jobs/` to see the job.
5. `POST /applications/` with the `job_id` → note the application's `id`.
6. Recruiter login → `POST /applications/{id}/decision`.
7. `GET /notifications/` as the candidate → the acceptance must appear.

This flow writes real rows to the service databases.

## Common response codes

| Code | Meaning |
|---|---|
| `200` / `201` | Success |
| `400` | Malformed input (for example an `id` that is not a UUID) |
| `401` | Token missing or invalid (expired or wrong signature) |
| `403` | Wrong role or owner |
| `404` | Does not exist, or you do not have permission to see it |
| `409` | Conflict: already applied, job closed, or transition not allowed |
| `413` | Request body over 64 KB (each service enforces this limit; the gateway itself accepts up to 10 MB) |
| `429` | Too many login attempts |
| `503` | Dependency down (for example the database or Kafka) |
