import io

from cryptography.hazmat.primitives import serialization
from fastapi.testclient import TestClient

from auth.config import Settings
from auth.main import Deps, create_app


def _app(key_file):
    # No database: the closed registration must answer before any repository call.
    settings = Settings(database_url="postgresql://unused", jwt_private_key_file=key_file)
    key = serialization.load_pem_private_key(key_file.read_bytes(), password=None)
    return create_app(settings, Deps(key=key, ping=lambda: True))


def test_register_route_does_not_exist(key_file):
    client = TestClient(_app(key_file), raise_server_exceptions=False)
    response = client.post(
        "/register",
        json={"email": "a@example.com", "password": "correct horse 9", "role": "candidate"},
    )
    assert response.status_code == 404


def test_provision_accounts_are_exactly_two():
    from auth.provision import ACCOUNTS

    assert ACCOUNTS == (
        ("seed-recruiter@example.com", "recruiter"),
        ("seed-candidate@example.com", "candidate"),
    )


def test_provision_rejects_a_short_password(monkeypatch):
    import sys

    from auth.provision import main

    monkeypatch.setattr(sys, "stdin", io.StringIO("short"))
    assert main() == 2
