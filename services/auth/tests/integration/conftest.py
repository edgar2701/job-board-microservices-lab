"""Integration tier: a real Postgres in a testcontainers container. Needs Docker.

Run with `just auth-test-integration` (pytest -m integration). Everything in this
directory is marked integration, so the default `uv run pytest` never starts it.
"""

import uuid
from pathlib import Path

import psycopg
import pytest
from cryptography.hazmat.primitives import serialization
from testcontainers.community.postgres import PostgresContainer

pytestmark = pytest.mark.integration


@pytest.fixture(scope="session")
def pg_container():
    with PostgresContainer(
        "postgres:17-alpine", username="test", password="test", dbname="postgres"
    ) as container:
        yield container


@pytest.fixture(scope="session")
def pg_base_url(pg_container) -> str:
    # Testcontainers returns a SQLAlchemy-style URL; psycopg 3 takes plain postgresql://
    return pg_container.get_connection_url().replace("+psycopg2", "")


@pytest.fixture
def database_url(pg_base_url: str) -> str:
    """A fresh database per test, so tests never see each other's rows."""
    name = "t_" + uuid.uuid4().hex
    with psycopg.connect(pg_base_url, autocommit=True) as conn:
        conn.execute(f'CREATE DATABASE "{name}"')
    base = pg_base_url.rsplit("/", 1)[0]
    return f"{base}/{name}"


@pytest.fixture
def db_pool(database_url: str):
    from psycopg_pool import ConnectionPool

    from auth.db import migrate

    pool = ConnectionPool(database_url, min_size=1, max_size=4, open=True)
    try:
        migrate(pool)
        yield pool
    finally:
        pool.close()


@pytest.fixture
def client(database_url: str, db_pool, key_file: Path):
    from fastapi.testclient import TestClient

    from auth.config import Settings
    from auth.db import ping
    from auth.main import Deps, create_app

    key = serialization.load_pem_private_key(key_file.read_bytes(), password=None)
    settings = Settings(database_url=database_url, jwt_private_key_file=key_file)
    app = create_app(
        settings,
        Deps(key=key, ping=lambda: ping(db_pool), pool=db_pool),
    )
    return TestClient(app, raise_server_exceptions=False)
