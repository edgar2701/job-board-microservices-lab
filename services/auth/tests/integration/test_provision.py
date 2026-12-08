import io
import sys

import jwt
import psycopg
import pytest

pytestmark = pytest.mark.integration

PASSWORD = "seed-lab-password-1"
RECRUITER = "seed-recruiter@example.com"
CANDIDATE = "seed-candidate@example.com"


def _provision(monkeypatch, database_url, password=PASSWORD):
    from auth.provision import main

    monkeypatch.setenv("DATABASE_URL", database_url)
    monkeypatch.setattr(sys, "stdin", io.StringIO(password))
    return main()


def _rows(database_url):
    with psycopg.connect(database_url) as conn:
        return conn.execute("SELECT user_id, email, role FROM credentials ORDER BY email").fetchall()


def test_provision_creates_exactly_two_accounts_with_roles(monkeypatch, database_url, capsys):
    assert _provision(monkeypatch, database_url) == 0
    rows = _rows(database_url)
    assert [(email, role) for _, email, role in rows] == [(CANDIDATE, "candidate"), (RECRUITER, "recruiter")]
    out = capsys.readouterr().out
    assert f"provision: {RECRUITER} recruiter created" in out
    assert f"provision: {CANDIDATE} candidate created" in out
    assert PASSWORD not in out


def test_provision_twice_keeps_user_ids_and_count(monkeypatch, database_url, capsys):
    assert _provision(monkeypatch, database_url) == 0
    first = _rows(database_url)
    assert _provision(monkeypatch, database_url) == 0
    second = _rows(database_url)
    assert len(second) == 2
    assert [row[0] for row in second] == [row[0] for row in first]
    assert "updated" in capsys.readouterr().out


def test_provisioned_recruiter_logs_in_with_role_recruiter(monkeypatch, database_url, client):
    assert _provision(monkeypatch, database_url) == 0
    response = client.post("/login", json={"email": RECRUITER, "password": PASSWORD})
    assert response.status_code == 200, response.text
    claims = jwt.decode(response.json()["access_token"], options={"verify_signature": False})
    assert claims["role"] == "recruiter"
