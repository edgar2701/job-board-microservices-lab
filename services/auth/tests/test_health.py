import threading
import time

import pytest

from cryptography.hazmat.primitives import serialization
from fastapi.testclient import TestClient

from auth.config import Settings
from auth.main import Deps, create_app


def _settings(key_file) -> Settings:
    return Settings(
        database_url="postgresql://unused",
        jwt_private_key_file=key_file,
    )


@pytest.fixture
def key(pem_factory):
    return serialization.load_pem_private_key(pem_factory(2048), password=None)


def test_health_up(key_file, key):
    app = create_app(_settings(key_file), Deps(key=key, ping=lambda: True))
    client = TestClient(app)
    response = client.get("/health")
    assert response.status_code == 200
    assert response.json() == {"status": "up"}


def test_health_down_when_ping_fails(key_file, key):
    app = create_app(_settings(key_file), Deps(key=key, ping=lambda: False))
    client = TestClient(app)
    response = client.get("/health")
    assert response.status_code == 503
    assert response.json() == {"status": "down"}


def test_health_down_when_ping_raises(key_file, key):
    def boom():
        raise RuntimeError("secret detail")

    app = create_app(_settings(key_file), Deps(key=key, ping=boom))
    client = TestClient(app)
    response = client.get("/health")
    assert response.status_code == 503
    assert response.json() == {"status": "down"}
    assert "secret detail" not in response.text


def test_health_bounded_when_ping_hangs(key_file, key):
    release = threading.Event()

    def hang():
        release.wait(30)
        return True

    app = create_app(_settings(key_file), Deps(key=key, ping=hang))
    client = TestClient(app)
    started = time.monotonic()
    try:
        response = client.get("/health")
        elapsed = time.monotonic() - started
    finally:
        release.set()
    assert response.status_code == 503
    assert response.json() == {"status": "down"}
    assert elapsed < 3.5


def test_repeated_health_calls_during_a_hung_ping_do_not_leak_threads(key_file, key):
    release = threading.Event()

    def hang():
        release.wait(30)
        return True

    app = create_app(_settings(key_file), Deps(key=key, ping=hang))
    client = TestClient(app)
    threads_before = threading.active_count()
    try:
        for _ in range(10):
            started = time.monotonic()
            response = client.get("/health")
            assert response.status_code == 503
            assert response.json() == {"status": "down"}
            assert time.monotonic() - started < 3.0
        assert threading.active_count() - threads_before <= 1
    finally:
        release.set()
