"""Provision the two lab accounts. The password comes on stdin; nothing secret is printed."""

import os
import sys
import unicodedata

from psycopg_pool import ConnectionPool

from auth import security
from auth.db import CredentialRepo, migrate

ACCOUNTS = (
    ("seed-recruiter@example.com", "recruiter"),
    ("seed-candidate@example.com", "candidate"),
)

EXIT_USAGE = 2


def _password_is_acceptable(password: str) -> bool:
    if not 8 <= len(password) <= 128:
        return False
    return not any(unicodedata.category(ch) == "Cc" for ch in password)


def main() -> int:
    password = sys.stdin.read().rstrip("\n")
    if not _password_is_acceptable(password):
        print("provision: password must be 8-128 characters with no control characters", file=sys.stderr)
        return EXIT_USAGE
    database_url = os.environ.get("DATABASE_URL")
    if not database_url:
        print("provision: DATABASE_URL is not set", file=sys.stderr)
        return EXIT_USAGE

    with ConnectionPool(database_url, min_size=1, max_size=2, open=True) as pool:
        migrate(pool)
        repo = CredentialRepo(pool)
        password_hash = security.hash_password(password)
        for email, role in ACCOUNTS:
            created = repo.upsert(email, password_hash, role)
            print(f"provision: {email} {role} {'created' if created else 'updated'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
