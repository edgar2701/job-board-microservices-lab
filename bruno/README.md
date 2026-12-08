# Training Bruno collection

The collection calls the API through the gateway at `http://127.0.0.1:8088`. The same requests are documented as curl commands in `docs/api-curl.md`.

## Open
1. In Bruno: **Open Collection** and choose the `bruno/` folder.
2. Top right, choose the **lab** environment.
3. In the environment's **Configure**, fill in `seedPassword`. It is a secret variable: its value is not saved in the collection files, so do not write it into them.

## Order of use
1. `01 Auth / Recruiter login` and `01 Auth / Candidate login`: save the tokens in runtime variables (`tokenRecruiter`, `tokenCandidate`).
2. `02 Jobs / Create job (recruiter)`: saves `jobId`.
3. `03 Applications / Apply (candidate)`: saves `applicationId`.
4. For `Mark as read`, put the `notificationId` you want to use in the environment (it is not filled in automatically).

Tokens last 3600 s: if they expire, log in again.

## Warnings
- Creating, applying, withdrawing, deciding and closing **write data** in the lab.
- There is no registration. The two seed accounts (`seed-recruiter@example.com`, `seed-candidate@example.com`) are the only accounts; `just seed` or `just auth-provision` creates them.
- `Withdraw (final)` is final and cannot be repeated for the same job.

## Folders
- **01 Auth** to **05 Notifications**: the requests for each service.
- **06 Users**: `Create profile (candidate)` (saves `candidateUserId`), `Get own profile` and `Update own profile` (`PATCH`, owner only).
- **07 Error cases**: `No token: 401`, `Invalid token: 401`, `Candidate creates job: 403`, `Nonexistent job: 404`, `Malformed id: 400`, `Job without title: 400`, `Apply twice: 409`, `Login with wrong password: 401` and `Users without token: 401`.

Each error request has a `tests` block with the expected code: when you run it, Bruno shows PASS or FAIL.

Before running the error requests that depend on data, do the logins and, for 409, apply first with `03 Applications / Apply (candidate)`.

The `Login with wrong password` request counts against Auth's limit of 5 attempts per 900 seconds (15 minutes) for that email and client IP: run it only once in each window.
