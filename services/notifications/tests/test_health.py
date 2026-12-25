import threading
import time


class Stopped:
    def alive(self) -> bool:
        return False


class Running:
    def alive(self) -> bool:
        return True


def test_health_is_up_without_a_token(make_app):
    from fastapi.testclient import TestClient

    response = TestClient(make_app()).get("/health")
    assert response.status_code == 200
    assert response.json() == {"status": "up"}


def test_health_down_when_ping_is_false(make_app):
    from fastapi.testclient import TestClient

    response = TestClient(make_app(ping=lambda: False)).get("/health")
    assert response.status_code == 503
    assert response.json() == {"status": "down"}


def test_health_down_when_ping_raises_without_detail(make_app):
    from fastapi.testclient import TestClient

    def boom():
        raise RuntimeError("dynamo secret detail")

    response = TestClient(make_app(ping=boom)).get("/health")
    assert response.status_code == 503
    assert response.json() == {"status": "down"}
    assert "secret detail" not in response.text


def test_hanging_ping_is_answered_503_within_the_bound(make_app):
    from fastapi.testclient import TestClient

    release = threading.Event()

    def hang():
        release.wait(30)
        return True

    client = TestClient(make_app(ping=hang))
    started = time.monotonic()
    try:
        response = client.get("/health")
        elapsed = time.monotonic() - started
    finally:
        release.set()
    assert response.status_code == 503
    assert response.json() == {"status": "down"}
    assert elapsed < 3.0


def _wait_for_threads(limit: int) -> int:
    """The worker threads of the test client end shortly after each request, so give them a moment to go away."""
    deadline = time.monotonic() + 5
    while threading.active_count() > limit and time.monotonic() < deadline:
        time.sleep(0.01)
    return threading.active_count()


def test_repeated_calls_during_a_hung_ping_do_not_pile_up_threads(make_app):
    from fastapi.testclient import TestClient

    release = threading.Event()

    def hang():
        release.wait(30)
        return True

    client = TestClient(make_app(ping=hang))
    before = threading.active_count()
    try:
        for _ in range(10):
            started = time.monotonic()
            response = client.get("/health")
            assert response.status_code == 503
            assert time.monotonic() - started < 3.0
        assert _wait_for_threads(before + 1) <= before + 1
    finally:
        release.set()


def test_stopped_consumer_is_503(make_app):
    from fastapi.testclient import TestClient

    response = TestClient(make_app(consumer=Stopped())).get("/health")
    assert response.status_code == 503
    assert response.json() == {"status": "down", "consumer": "stopped"}


def test_stopped_worker_is_503(make_app):
    from fastapi.testclient import TestClient

    response = TestClient(make_app(worker=Stopped())).get("/health")
    assert response.status_code == 503
    assert response.json() == {"status": "down", "worker": "stopped"}


def test_running_threads_are_up(make_app):
    from fastapi.testclient import TestClient

    response = TestClient(make_app(consumer=Running(), worker=Running())).get("/health")
    assert response.status_code == 200
    assert response.json() == {"status": "up"}


def test_kafka_off_means_no_consumer_and_still_healthy(make_app):
    from fastapi.testclient import TestClient

    response = TestClient(make_app(consumer=None)).get("/health")
    assert response.status_code == 200


def test_hung_ping_is_not_resubmitted_and_recovers(make_app):
    from fastapi.testclient import TestClient

    release = threading.Event()
    calls: list[int] = []

    def hang():
        calls.append(1)
        release.wait(30)
        return True

    client = TestClient(make_app(ping=hang))
    try:
        for _ in range(10):
            assert client.get("/health").status_code == 503
        # Ten requests during the hang start exactly one ping: nothing queues up behind it.
        assert len(calls) == 1
    finally:
        release.set()
    deadline = time.monotonic() + 5
    while True:
        response = client.get("/health")
        if response.status_code == 200 or time.monotonic() > deadline:
            break
        time.sleep(0.05)
    assert response.status_code == 200
    # The one stuck ping, plus the recovery ping: the queued requests were never run later.
    assert len(calls) == 2
