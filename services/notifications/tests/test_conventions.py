import io
import json
import re

import pytest

from notifications import logs

PROBLEM = "application/problem+json"
HEX32 = re.compile(r"[0-9a-f]{32}")


def test_request_id_is_reused_when_well_formed(client):
    response = client.get("/health", headers={"X-Request-Id": "abc.DEF-123_x"})
    assert response.headers["x-request-id"] == "abc.DEF-123_x"


def test_request_id_is_generated_when_absent(client):
    response = client.get("/health")
    assert HEX32.fullmatch(response.headers["x-request-id"])


@pytest.mark.parametrize("bad", [b"bad id with spaces", b"x" * 129, "café".encode("utf-8")])
def test_malformed_request_id_is_replaced_and_echoed(client, bad):
    # Raw bytes: httpx cannot send non-ASCII header text, and the server must cope with raw bytes anyway.
    response = client.get("/health", headers=[(b"x-request-id", bad)])
    echoed = response.headers["x-request-id"]
    assert echoed.encode("ascii") != bad
    assert HEX32.fullmatch(echoed)


def test_request_id_is_echoed_on_401_404_405_and_413(client):
    rid = "trace-me-1"
    assert client.get("/_probe", headers={"X-Request-Id": rid}).headers["x-request-id"] == rid
    assert client.get("/nope", headers={"X-Request-Id": rid}).headers["x-request-id"] == rid
    assert client.post("/health", headers={"X-Request-Id": rid}).headers["x-request-id"] == rid
    big = client.post("/health", content=b"x" * (64 * 1024 + 1), headers={"X-Request-Id": rid})
    assert big.status_code == 413
    assert big.headers["x-request-id"] == rid


def test_404_is_problem_json_without_details(client):
    response = client.get("/nope/at/all")
    assert response.status_code == 404
    assert response.headers["content-type"].startswith(PROBLEM)
    body = response.json()
    assert body["status"] == 404
    assert body["title"] == "Not Found"
    assert "Traceback" not in response.text


def test_405_is_problem_json_and_keeps_allow(client):
    response = client.post("/health")
    assert response.status_code == 405
    assert response.headers["content-type"].startswith(PROBLEM)
    assert "GET" in response.headers["allow"]
    assert response.json()["status"] == 405


def test_64kb_body_is_not_refused_as_too_large(client):
    response = client.post("/probe/echo", content=b"x" * (64 * 1024))
    assert response.status_code == 200
    assert response.json() == {"bytes": 64 * 1024}


def test_64kb_plus_one_declared_is_413_on_echo(client):
    response = client.post("/probe/echo", content=b"x" * (64 * 1024 + 1))
    assert response.status_code == 413
    assert response.json()["status"] == 413


def test_64kb_plus_one_declared_is_413(client):
    response = client.post("/health", content=b"x" * (64 * 1024 + 1))
    assert response.status_code == 413
    assert response.headers["content-type"].startswith(PROBLEM)
    assert response.json()["status"] == 413


def test_64kb_exact_chunked_is_not_refused(client):
    def gen():
        yield b"x" * (64 * 1024 // 2)
        yield b"x" * (64 * 1024 // 2)

    response = client.post("/probe/echo", content=gen())
    assert response.status_code == 200
    assert response.json() == {"bytes": 64 * 1024}


def test_64kb_plus_one_chunked_is_413(client):
    def gen():
        yield b"x" * (64 * 1024)
        yield b"x"

    response = client.post("/health", content=gen())
    assert response.status_code == 413


def test_unhandled_error_is_500_problem_json_without_detail(client):
    response = client.get("/_boom")
    assert response.status_code == 500
    assert response.headers["content-type"].startswith(PROBLEM)
    assert "internal secret detail" not in response.text
    assert response.json()["status"] == 500


def test_access_log_is_json_with_the_required_fields_and_no_secrets(make_app, settings):
    from fastapi.testclient import TestClient

    stream = io.StringIO()
    logs.configure_logging(stream)
    try:
        client = TestClient(make_app(), raise_server_exceptions=False)
        token = "eyJhbGciOiJSUzI1NiJ9.secret-token-value.sig"
        client.get("/_probe", headers={"Authorization": f"Bearer {token}"}, params={"q": "queryvalue"})
        client.get("/health", headers={"X-Request-Id": "log-check-1"})
    finally:
        logs.configure_logging(io.StringIO())
    lines = [json.loads(line) for line in stream.getvalue().splitlines() if line.strip()]
    records = [line for line in lines if "method" in line]
    assert len(records) == 2
    probe, health = records
    assert probe["method"] == "GET" and probe["path"] == "/_probe" and probe["status"] == 401
    assert health["path"] == "/health" and health["status"] == 200
    assert health["request_id"] == "log-check-1"
    assert isinstance(health["duration_ms"], float)
    assert health["trace_id"] == "" and health["span_id"] == ""
    text = stream.getvalue()
    assert "secret-token-value" not in text
    assert "queryvalue" not in text
    assert "authorization" not in text.lower()
