"""The app starts the background threads at startup and stops them on shutdown, stop event first."""

import threading

from fastapi.testclient import TestClient


class Background:
    def __init__(self, name, log, stop_event):
        self.name = name
        self.log = log
        self.stop_event = stop_event
        self.running = False

    def start(self):
        self.running = True
        self.log.append(("start", self.name))

    def stop(self, timeout):
        self.log.append(("stop", self.name, timeout, self.stop_event.is_set()))
        self.running = False
        return True

    def alive(self):
        return self.running


def test_threads_start_before_serving_and_stop_after_the_stop_event_is_set(make_app):
    log: list = []
    stop_event = threading.Event()
    consumer = Background("consumer", log, stop_event)
    worker = Background("worker", log, stop_event)
    app = make_app(consumer=consumer, worker=worker)
    app.state.deps.stop_event = stop_event
    with TestClient(app) as client:
        assert log == [("start", "consumer"), ("start", "worker")]
        assert client.get("/health").status_code == 200
    assert ("stop", "consumer", 10, True) in log
    assert ("stop", "worker", 10, True) in log
    assert stop_event.is_set()
