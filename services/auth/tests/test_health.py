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


def _wait_for_threads(limit: int) -> int:
    """The worker threads of the test client end shortly after each request, so give them a moment to go away."""
    deadline = time.monotonic() + 5
    while threading.active_count() > limit and time.monotonic() < deadline:
        time.sleep(0.01)
    return threading.active_count()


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
        assert _wait_for_threads(threads_before + 1) <= threads_before + 1
    finally:
        release.set()


def test_hung_ping_is_not_resubmitted(key_file, key):
    # /health calls during a hang must not queue more pings behind it. When the hang ends,
    # only the first ping may have run; queued ones would run now and raise the count.
    release = threading.Event()
    runs = []

    def hang():
        runs.append(1)
        release.wait(30)
        return True

    app = create_app(_settings(key_file), Deps(key=key, ping=hang))
    client = TestClient(app)
    try:
        for _ in range(5):
            assert client.get("/health").status_code == 503
    finally:
        release.set()
    time.sleep(0.5)
    assert len(runs) == 1, f"{len(runs)} pings ran: calls during the hang were queued"


def test_concurrent_health_waits_for_a_slow_healthy_ping(key_file, key):
    # A second /health during a slow but healthy ping shares that ping's result instead of answering 503 (review
    # finding on the T15 commit). It waits for the in-flight ping; it never queues another one.
    def slow_ok():
        time.sleep(1.0)
        return True

    app = create_app(_settings(key_file), Deps(key=key, ping=slow_ok))
    client = TestClient(app)
    first_status = []
    first = threading.Thread(target=lambda: first_status.append(client.get("/health").status_code))
    first.start()
    time.sleep(0.2)
    second_status = client.get("/health").status_code
    first.join()
    assert first_status == [200]
    assert second_status == 200
