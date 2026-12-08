from dataclasses import dataclass
from pathlib import Path
from uuid import UUID, uuid4

import psycopg
from psycopg_pool import ConnectionPool

MIGRATIONS_DIR = Path(__file__).resolve().parents[2] / "migrations"
MIGRATION_LOCK_ID = 727001  # serializes concurrent migrators across processes
UNIQUE_VIOLATION = "23505"


class DuplicateEmail(Exception):
    pass


@dataclass(frozen=True)
class Credential:
    user_id: UUID
    email: str
    password_hash: str
    role: str


def _migration_files() -> list[tuple[int, Path]]:
    files = [(int(p.name[1:].split("__", 1)[0]), p) for p in MIGRATIONS_DIR.glob("V*__*.sql")]
    return sorted(files)


def migrate(pool: ConnectionPool) -> list[str]:
    """Apply pending V<n>__*.sql files in one transaction; returns the names applied."""
    applied = []
    with pool.connection() as conn, conn.transaction():
        conn.execute("SELECT pg_advisory_xact_lock(%s)", (MIGRATION_LOCK_ID,))
        conn.execute(
            "CREATE TABLE IF NOT EXISTS schema_migrations ("
            " version int PRIMARY KEY, name text NOT NULL,"
            " applied_at timestamptz NOT NULL DEFAULT now())"
        )
        done = {row[0] for row in conn.execute("SELECT version FROM schema_migrations")}
        for version, path in _migration_files():
            if version in done:
                continue
            conn.execute(path.read_text())
            conn.execute(
                "INSERT INTO schema_migrations (version, name) VALUES (%s, %s)",
                (version, path.name),
            )
            applied.append(path.name)
    return applied


def ping(pool: ConnectionPool) -> bool:
    with pool.connection(timeout=1.5) as conn:
        conn.execute("SET LOCAL statement_timeout = '1500ms'")
        conn.execute("SELECT 1")
    return True


class CredentialRepo:
    def __init__(self, pool: ConnectionPool):
        self._pool = pool

    def create(self, email: str, password_hash: str, role: str) -> Credential:
        credential = Credential(uuid4(), email, password_hash, role)
        try:
            with self._pool.connection() as conn:
                conn.execute(
                    "INSERT INTO credentials (user_id, email, password_hash, role)"
                    " VALUES (%s, %s, %s, %s)",
                    (credential.user_id, email, password_hash, role),
                )
        except psycopg.Error as exc:
            if exc.sqlstate == UNIQUE_VIOLATION:
                raise DuplicateEmail from None
            raise
        return credential

    def upsert(self, email: str, password_hash: str, role: str) -> bool:
        """True when the account was created, False when an existing one was updated."""
        with self._pool.connection() as conn:
            row = conn.execute(
                "INSERT INTO credentials (user_id, email, password_hash, role)"
                " VALUES (%s, %s, %s, %s)"
                " ON CONFLICT (lower(email)) DO UPDATE"
                "   SET password_hash = EXCLUDED.password_hash,"
                "       role = EXCLUDED.role"
                " RETURNING (xmax = 0)",
                (uuid4(), email, password_hash, role),
            ).fetchone()
        return bool(row[0])

    def find_by_email(self, email: str) -> Credential | None:
        with self._pool.connection() as conn:
            row = conn.execute(
                "SELECT user_id, email, password_hash, role FROM credentials"
                " WHERE lower(email) = lower(%s)",
                (email,),
            ).fetchone()
        return Credential(*row) if row else None
