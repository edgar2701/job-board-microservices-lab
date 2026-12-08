import hashlib
import io
import json
import logging
import re
import socket
import threading
import time

import fakeredis
import pytest
from fastapi.testclient import TestClient

from auth import security
from auth.db import CredentialRepo

pytestmark = pytest.mark.integration

PASSWORD = "correct horse 9"
PROBLEM = "application/problem+json"
IP = "1.2.3.4"


def register(client, email="ada@example.com", password=PASSWORD, role="candidate"):
    # Registration is closed: the account is created directly in the database, as auth.provision does.
    credential = CredentialRepo(client.app.state.deps.pool).create(
        email, security.hash_password(password), role
    )
    return {"id": str(credential.user_id), "email": credential.email, "role": credential.role}


def login(client, email="ada@example.com", password=PASSWORD):
    return client.post("/login", json={"email": email, "password": password})


@pytest.fixture
def valkey():
    """In-memory stand-in for Valkey. Each test gets its own server, so no state leaks."""
    return fakeredis.FakeRedis(server=fakeredis.FakeServer())


@pytest.fixture
def silent_valkey():
    """A socket that accepts connections and never answers."""
    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    listener.bind(("127.0.0.1", 0))
    listener.listen(16)
    listener.settimeout(0.2)
    held = []
    stop = threading.Event()

    def accept_loop():
        while not stop.is_set():
            try:
                conn, _ = listener.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            held.append(conn)

    thread = threading.Thread(target=accept_loop, daemon=True)
    thread.start()
    port = listener.getsockname()[1]
    try:
        yield f"redis://:silent-pw@127.0.0.1:{port}/0"
    finally:
        stop.set()
        thread.join(timeout=2)
        for conn in held:
            conn.close()
        listener.close()


def _client(database_url, db_pool, key_file, throttle, client_addr=(IP, 5000)):
    from cryptography.hazmat.primitives import serialization

    from auth.config import Settings
    from auth.db import ping
    from auth.main import Deps, create_app

    key = serialization.load_pem_private_key(key_file.read_bytes(), password=None)
    settings = Settings(database_url=database_url, jwt_private_key_file=key_file)
    app = create_app(
        settings,
        Deps(key=key, ping=lambda: ping(db_pool), pool=db_pool, throttle=throttle),
    )
    return TestClient(app, client=client_addr, raise_server_exceptions=False)


@pytest.fixture
def throttled(database_url, db_pool, key_file, valkey):
    from auth.throttle import LoginThrottle

    return _client(database_url, db_pool, key_file, LoginThrottle(valkey))


@pytest.fixture
def access_log():
    from auth import logs

    buffer = io.StringIO()
    logs.configure_logging(buffer)

    def lines():
        return [json.loads(line) for line in buffer.getvalue().splitlines() if line.strip()]

    return lines, buffer


# --- throttling -------------------------------------------------------------


def test_sixth_attempt_is_429_with_retry_after_even_with_the_right_password(throttled):
    register(throttled)
    for _ in range(5):
        assert login(throttled, password="wrong password 1").status_code == 401
    response = login(throttled)
    assert response.status_code == 429
    assert response.headers["content-type"].startswith(PROBLEM)
    assert int(response.headers["retry-after"]) > 0
    assert "access_token" not in response.text


def test_another_email_or_another_ip_is_not_affected(throttled):
    register(throttled)
    register(throttled, "grace@example.com")
    for _ in range(5):
        login(throttled, password="wrong password 1")
    assert login(throttled).status_code == 429
    assert login(throttled, "grace@example.com").status_code == 200
    other_ip = TestClient(throttled.app, client=("5.6.7.8", 1), raise_server_exceptions=False)
    assert login(other_ip).status_code == 200


def test_success_before_the_limit_clears_the_counter(throttled):
    register(throttled)
    for _ in range(4):
        assert login(throttled, password="wrong password 1").status_code == 401
    assert login(throttled).status_code == 200
    for _ in range(4):
        assert login(throttled, password="wrong password 1").status_code == 401
    assert login(throttled).status_code == 200


def test_overlong_email_counts_as_a_failure(throttled):
    for _ in range(5):
        assert login(throttled, "a" * 300 + "@example.com", "x").status_code == 401
    assert login(throttled, "a" * 300 + "@example.com", "x").status_code == 429


def test_failure_key_has_the_auth_prefix_and_a_ttl_of_at_most_900(throttled, valkey):
    register(throttled)
    login(throttled, "ADA@example.com", "wrong password 1")
    login(throttled, "ada@example.com", "wrong password 1")
    keys = list(valkey.scan_iter("auth:*"))
    assert len(keys) == 1
    digest = hashlib.sha256(b"ada@example.com").hexdigest()
    assert keys[0].decode() == f"auth:fail:{digest}:{IP}"
    ttl = valkey.ttl(keys[0])
    assert 0 < ttl <= 900
    assert valkey.get(keys[0]) == b"2"


def test_unusable_email_counts_as_a_failure(throttled):
    for _ in range(5):
        assert login(throttled, "a\x00@example.com", "x").status_code == 401
    assert login(throttled, "a\x00@example.com", "x").status_code == 429


def test_valkey_down_fails_open_and_warns_without_secrets(
    database_url, db_pool, key_file, caplog
):
    from auth.throttle import LoginThrottle, make_valkey

    dead_url = "redis://:dead-pw@127.0.0.1:1/0"
    client = _client(database_url, db_pool, key_file, LoginThrottle(make_valkey(dead_url)))
    caplog.set_level(logging.DEBUG)
    register(client)
    for _ in range(6):
        assert login(client, password="wrong password 1").status_code == 401
    assert login(client).status_code == 200
    warnings = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert warnings
    for record in caplog.records:
        text = record.getMessage()
        assert "dead-pw" not in text
        assert "127.0.0.1:1" not in text
        assert "redis://" not in text


def test_hung_valkey_still_answers_a_correct_login_quickly(
    database_url, db_pool, key_file, silent_valkey
):
    from auth.throttle import LoginThrottle, make_valkey

    client = _client(database_url, db_pool, key_file, LoginThrottle(make_valkey(silent_valkey)))
    register(client)
    started = time.monotonic()
    response = login(client)
    elapsed = time.monotonic() - started
    assert response.status_code == 200
    assert elapsed < 2.5


def test_forty_concurrent_wrong_logins_get_at_most_five_guesses(throttled):
    register(throttled)
    workers = 40
    barrier = threading.Barrier(workers)
    statuses = []
    statuses_lock = threading.Lock()

    def attempt():
        barrier.wait()
        status = login(throttled, password="wrong password 1").status_code
        with statuses_lock:
            statuses.append(status)

    threads = [threading.Thread(target=attempt) for _ in range(workers)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()

    assert len(statuses) == workers
    assert set(statuses) <= {401, 429}
    guesses = [status for status in statuses if status != 429]
    assert len(guesses) <= 5
    assert statuses.count(429) == workers - len(guesses)


def test_each_login_warns_at_most_once_when_valkey_is_down(database_url, db_pool, key_file, caplog):
    from auth.throttle import LoginThrottle, make_valkey

    dead_url = "redis://:dead-pw@127.0.0.1:1/0"
    client = _client(database_url, db_pool, key_file, LoginThrottle(make_valkey(dead_url)))
    register(client)
    caplog.set_level(logging.DEBUG)

    def warnings():
        return [r for r in caplog.records if r.levelno == logging.WARNING]

    caplog.clear()
    assert login(client, password="wrong password 1").status_code == 401
    assert len(warnings()) == 1
    caplog.clear()
    assert login(client).status_code == 200
    assert len(warnings()) == 1


# --- HTTP conventions -------------------------------------------------------


@pytest.mark.parametrize("sent", ["bad id!", "a" * 129, "white space"])
def test_invalid_request_id_is_replaced(client, sent):
    response = client.get("/health", headers={"X-Request-Id": sent})
    echoed = response.headers["x-request-id"]
    assert echoed != sent
    assert re.fullmatch(r"[A-Za-z0-9._-]{1,128}", echoed)


def test_valid_request_id_is_echoed(client):
    response = client.get("/health", headers={"X-Request-Id": "abc.DEF_123-x"})
    assert response.headers["x-request-id"] == "abc.DEF_123-x"


def test_generated_request_id_is_present_without_a_header(client):
    response = client.get("/health")
    assert re.fullmatch(r"[A-Za-z0-9._-]{1,128}", response.headers["x-request-id"])


def _login_body_of_size(size: int) -> bytes:
    prefix = b'{"email":"a@example.com","password":"x","pad":"'
    suffix = b'"}'
    body = prefix + b"x" * (size - len(prefix) - len(suffix)) + suffix
    assert len(body) == size
    return body


def test_exactly_64_kb_is_accepted(client):
    response = client.post(
        "/login", content=_login_body_of_size(64 * 1024),
        headers={"content-type": "application/json"},
    )
    assert response.status_code == 401


def test_64_kb_plus_one_declared_is_413(client):
    response = client.post(
        "/login", content=_login_body_of_size(64 * 1024 + 1),
        headers={"content-type": "application/json"},
    )
    assert response.status_code == 413
    assert response.headers["content-type"].startswith(PROBLEM)


def test_64_kb_plus_one_streamed_without_content_length_is_413(client):
    chunk = b"x" * 1024

    def stream():
        for _ in range(64):
            yield chunk
        yield b"x"

    response = client.post(
        "/login", content=stream(), headers={"content-type": "application/json"}
    )
    assert response.status_code == 413
    assert response.headers["content-type"].startswith(PROBLEM)


def test_404_and_405_are_problem_json(client):
    wrong_method = client.get("/login")
    assert wrong_method.status_code == 405
    assert wrong_method.headers["content-type"].startswith(PROBLEM)
    assert "POST" in wrong_method.headers["allow"]
    missing = client.get("/nope")
    assert missing.status_code == 404
    assert missing.headers["content-type"].startswith(PROBLEM)


def test_span_ids_are_hex_when_a_span_is_active_and_empty_otherwise():
    from opentelemetry.sdk.trace import TracerProvider

    from auth.logs import span_ids

    assert span_ids() == ("", "")
    tracer = TracerProvider().get_tracer("test")
    with tracer.start_as_current_span("probe") as span:
        trace_id, span_id = span_ids()
        context = span.get_span_context()
    assert trace_id == format(context.trace_id, "032x")
    assert span_id == format(context.span_id, "016x")
    assert re.fullmatch(r"[0-9a-f]{32}", trace_id)
    assert re.fullmatch(r"[0-9a-f]{16}", span_id)


def test_access_log_has_top_level_fields_and_no_secrets(client, access_log):
    lines, _ = access_log
    secret_token = "tok-SECRET-123456"
    secret_password = "Sup3r-Secret-pw-42"
    register(client, password=secret_password)
    client.post(
        "/login",
        json={"email": "ada@example.com", "password": secret_password},
        headers={"Authorization": f"Bearer {secret_token}", "X-Request-Id": "req-42"},
    )
    records = [line for line in lines() if line.get("path") == "/login"]
    assert records
    record = records[-1]
    assert record["method"] == "POST"
    assert record["status"] == 200
    assert record["request_id"] == "req-42"
    assert isinstance(record["duration_ms"], (int, float)) and record["duration_ms"] >= 0
    assert record["trace_id"] == "" and record["span_id"] == ""
    raw = json.dumps(lines())
    assert secret_token not in raw
    assert secret_password not in raw
    assert "authorization" not in raw.lower()
