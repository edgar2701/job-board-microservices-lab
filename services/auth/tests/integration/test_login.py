import json
import logging
import uuid

import jwt
import pytest

from auth import security
from auth.db import CredentialRepo

pytestmark = pytest.mark.integration

PASSWORD = "correct horse 9"
PROBLEM = "application/problem+json"


def register(client, email="ada@example.com", password=PASSWORD, role="candidate"):
    # Registration is closed: the account is created directly in the database, as auth.provision does.
    credential = CredentialRepo(client.app.state.deps.pool).create(
        email, security.hash_password(password), role
    )
    return {"id": str(credential.user_id), "email": credential.email, "role": credential.role}


def login(client, email="ada@example.com", password=PASSWORD):
    return client.post("/login", json={"email": email, "password": password})


def _without_request_id(response):
    return {k: v for k, v in response.headers.items() if k != "x-request-id"}


def test_login_returns_a_token_that_verifies(client, public_pem):
    registered = register(client, role="recruiter")
    response = login(client)
    assert response.status_code == 200
    body = response.json()
    assert set(body) == {"access_token", "token_type", "expires_in"}
    assert body["token_type"] == "Bearer"
    assert body["expires_in"] == 3600

    token = body["access_token"]
    assert jwt.get_unverified_header(token) == {"alg": "RS256", "typ": "JWT"}
    claims = jwt.decode(
        token,
        public_pem,
        algorithms=["RS256"],
        audience="job-board",
        issuer="job-board-auth",
        options={"require": ["exp", "iat", "iss", "aud", "sub", "jti"]},
    )
    assert set(claims) == {"iss", "aud", "sub", "role", "iat", "exp", "jti"}
    assert claims["sub"] == registered["id"]
    assert len(claims["sub"]) == 36
    assert claims["role"] == "recruiter"
    assert claims["exp"] - claims["iat"] == 3600
    assert str(uuid.UUID(claims["jti"])) == claims["jti"]


def test_unknown_email_and_wrong_password_give_identical_401(client):
    register(client, "known@example.com")
    unknown = login(client, "nobody@example.com")
    wrong = login(client, "known@example.com", "wrong password 1")
    assert unknown.status_code == 401
    assert wrong.status_code == 401
    assert unknown.content == wrong.content
    # X-Request-Id is unique per response by design; everything else must match.
    assert _without_request_id(unknown) == _without_request_id(wrong)
    assert unknown.headers["www-authenticate"] == "Bearer"
    assert unknown.headers["content-type"].startswith(PROBLEM)


def test_both_failure_paths_pay_exactly_one_verification(client, monkeypatch):
    from auth import security

    register(client, "known@example.com")
    real_verify = security.verify_password
    calls = []

    def spy(stored_hash, password):
        calls.append(stored_hash)
        return real_verify(stored_hash, password)

    monkeypatch.setattr(security, "verify_password", spy)

    assert login(client, "nobody@example.com").status_code == 401
    assert len(calls) == 1
    assert calls[0] == security.DUMMY_HASH

    calls.clear()
    assert login(client, "known@example.com", "wrong password 1").status_code == 401
    assert len(calls) == 1


@pytest.mark.parametrize(
    "body",
    [
        {"email": 123, "password": PASSWORD},
        {"email": "ada@example.com"},
        {"email": "ada@example.com", "password": "x" * 129},
    ],
)
def test_login_shape_errors_give_400(client, body):
    response = client.post("/login", json=body)
    assert response.status_code == 400
    assert response.headers["content-type"].startswith(PROBLEM)


def test_login_rejects_malformed_json_with_400(client):
    response = client.post("/login", content=b"{", headers={"content-type": "application/json"})
    assert response.status_code == 400


@pytest.mark.parametrize("password", ["x", "pass\x00word", ""])
def test_login_applies_no_password_rules_beyond_shape(client, password):
    register(client)
    response = login(client, "nobody@example.com", password)
    assert response.status_code == 401


def test_login_with_malformed_email_is_401_not_400(client):
    assert login(client, "not-an-email", "x").status_code == 401


def test_password_and_hash_never_appear_in_responses_or_logs(client, database_url, caplog):
    import psycopg

    caplog.set_level(logging.DEBUG)
    secret = "Sup3r-Secret-pw-42"
    register(client, "logs@example.com", secret)
    login_response = login(client, "logs@example.com", secret)
    assert login_response.status_code == 200
    with psycopg.connect(database_url) as conn:
        stored_hash = conn.execute("SELECT password_hash FROM credentials").fetchone()[0]
    assert stored_hash.startswith("$argon2id$")

    texts = [login_response.text, json.dumps(caplog.messages)]
    texts += [record.getMessage() for record in caplog.records]
    for text in texts:
        assert secret not in text
        assert stored_hash not in text
        assert "$argon2" not in text


@pytest.fixture
def lookups(monkeypatch):
    from auth.db import CredentialRepo

    calls = []
    real_find = CredentialRepo.find_by_email

    def spy(self, email):
        calls.append(email)
        return real_find(self, email)

    monkeypatch.setattr(CredentialRepo, "find_by_email", spy)
    return calls


@pytest.mark.parametrize(
    "email",
    ["a\x00@example.com", "a\x07@example.com", "a" * 288 + "@example.com", "\ud800@example.com"],
)
def test_unusable_email_gives_the_same_401_as_an_unknown_email(client, monkeypatch, lookups, email):
    from auth import security

    register(client)
    reference = login(client, "nobody@example.com")
    calls = []
    real_verify = security.verify_password

    def spy(stored_hash, password):
        calls.append(stored_hash)
        return real_verify(stored_hash, password)

    monkeypatch.setattr(security, "verify_password", spy)
    lookups.clear()
    body = json.dumps({"email": email, "password": "x"}).encode()  # ASCII-escaped on the wire
    response = client.post("/login", content=body, headers={"content-type": "application/json"})
    assert response.status_code == 401
    assert response.content == reference.content
    assert _without_request_id(response) == _without_request_id(reference)
    assert calls == [security.DUMMY_HASH]
    assert lookups == []


def test_email_over_the_login_cap_is_the_same_401_without_lookup_or_hash(
    client, monkeypatch, lookups
):
    from auth import security

    register(client)
    reference = login(client, "nobody@example.com")
    calls = []
    monkeypatch.setattr(security, "verify_password", lambda *args: calls.append(args) or False)
    lookups.clear()
    response = login(client, "a" * 1025 + "@example.com", "x")
    assert response.status_code == 401
    assert response.content == reference.content
    assert _without_request_id(response) == _without_request_id(reference)
    assert lookups == []
    assert calls == []


def test_unexpected_error_is_500_without_details(client, db_pool):
    # Moved from test_register.py: an unexpected database failure answers a bare 500 on the login path too.
    db_pool.close()  # every query now fails with a non-validation error
    response = login(client, "boom@example.com")
    assert response.status_code == 500
    assert response.json() == {"type": "about:blank", "title": "Internal Server Error", "status": 500}
    assert "Traceback" not in response.text
