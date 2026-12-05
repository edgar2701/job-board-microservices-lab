import threading
import time
import uuid

import psycopg
import pytest
from fastapi.testclient import TestClient

pytestmark = pytest.mark.integration

PASSWORD = "correct horse 9"
RACE_ROUNDS = 20


def register(client, email="ada@example.com", password=PASSWORD, role="candidate"):
    return client.post("/register", json={"email": email, "password": password, "role": role})


def test_register_returns_201_with_canonical_uuid(client):
    response = register(client)
    assert response.status_code == 201
    body = response.json()
    assert set(body) == {"id", "email", "role"}
    assert len(body["id"]) == 36
    assert str(uuid.UUID(body["id"])) == body["id"]
    assert body["email"] == "ada@example.com"
    assert body["role"] == "candidate"


def test_duplicate_email_in_another_case_is_409(client):
    assert register(client, "Ada@example.com").status_code == 201
    response = register(client, "ada@example.COM")
    assert response.status_code == 409
    assert response.headers["content-type"].startswith("application/problem+json")


@pytest.mark.parametrize(
    "password",
    ["short7!", "x" * 129, "pass\x00word1", "pass\tword12", "pass\nword12", "pass\x7fword12"],
)
def test_password_rules_give_400_without_echoing_the_password(client, password):
    response = register(client, password=password)
    assert response.status_code == 400
    assert response.headers["content-type"].startswith("application/problem+json")
    assert password not in response.text


def test_128_character_password_is_accepted(client):
    assert register(client, password="x" * 128).status_code == 201


@pytest.mark.parametrize(
    "email, role",
    [("not-an-email", "candidate"), ("ada@example.com", "admin"), ("ada@example.com", None)],
)
def test_bad_email_or_role_gives_400(client, email, role):
    body = {"email": email, "password": PASSWORD}
    if role is not None:
        body["role"] = role
    response = client.post("/register", json=body)
    assert response.status_code == 400
    assert response.headers["content-type"].startswith("application/problem+json")


def test_unexpected_error_is_500_without_details(client, db_pool):
    db_pool.close()  # every query now fails with a non-validation error
    response = register(client, "boom@example.com")
    assert response.status_code == 500
    assert response.json() == {"type": "about:blank", "title": "Internal Server Error", "status": 500}
    assert "Traceback" not in response.text


def _wait_for_two_lock_waits(hold, timeout=15.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        waiting = hold.execute(
            "SELECT count(*) FROM pg_stat_activity "
            "WHERE datname = current_database() AND wait_event_type = 'Lock'"
        ).fetchone()[0]
        if waiting >= 2:
            return
        time.sleep(0.02)
    raise AssertionError("both registrations did not reach the unique index in time")


def test_concurrent_duplicate_registers_give_one_201_and_one_409(client, database_url):
    app = client.app
    for round_no in range(RACE_ROUNDS):
        email = f"race{round_no}@example.com"
        results = {}

        def worker(index, address):
            local = TestClient(app, raise_server_exceptions=False)
            results[index] = register(local, address).status_code

        # An uncommitted row with the same email makes both registrations block on the
        # unique index; rolling it back releases them, so exactly one insert can win.
        with psycopg.connect(database_url) as hold:
            hold.execute(
                "INSERT INTO credentials (user_id, email, password_hash, role) "
                "VALUES (gen_random_uuid(), %s, 'held-by-test', 'candidate')",
                (email,),
            )
            threads = [
                threading.Thread(target=worker, args=(0, email)),
                threading.Thread(target=worker, args=(1, email.upper())),
            ]
            try:
                for thread in threads:
                    thread.start()
                _wait_for_two_lock_waits(hold)
            finally:
                hold.rollback()
            for thread in threads:
                thread.join(timeout=30)

        assert sorted(results.values()) == [201, 409], f"round {round_no}: {results}"

    with psycopg.connect(database_url) as conn:
        total = conn.execute("SELECT count(*) FROM credentials").fetchone()[0]
    assert total == RACE_ROUNDS
