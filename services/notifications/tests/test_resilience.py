import logging
import random

import pytest

from notifications.resilience import CircuitBreaker, retry_async


class FakeClock:
    def __init__(self):
        self.now = 0.0

    def __call__(self):
        return self.now


def breaker(clock, threshold=5, reset=10.0):
    return CircuitBreaker(failure_threshold=threshold, reset_timeout=reset, clock=clock)


def trip(b, n=5):
    for _ in range(n):
        assert b.allow()
        b.record_failure()


def test_closed_opens_after_the_threshold_of_failures():
    clock = FakeClock()
    b = breaker(clock)
    for _ in range(4):
        assert b.allow()
        b.record_failure()
    assert b.state == "closed"
    assert b.allow()
    b.record_failure()
    assert b.state == "open"
    assert b.allow() is False


def test_a_success_resets_the_failure_count():
    clock = FakeClock()
    b = breaker(clock)
    for _ in range(4):
        b.record_failure()
    b.record_success()
    for _ in range(4):
        b.record_failure()
    assert b.state == "closed"


def test_open_stays_open_for_the_reset_timeout_then_admits_one_probe():
    clock = FakeClock()
    b = breaker(clock)
    trip(b)
    clock.now = 9.9
    assert b.allow() is False
    clock.now = 10.0
    assert b.allow() is True
    assert b.state == "half-open"


def test_half_open_admits_exactly_one_probe():
    clock = FakeClock()
    b = breaker(clock)
    trip(b)
    clock.now = 10.0
    assert b.allow() is True
    assert b.allow() is False
    assert b.allow() is False


def test_probe_success_closes_the_breaker():
    clock = FakeClock()
    b = breaker(clock)
    trip(b)
    clock.now = 10.0
    assert b.allow()
    b.record_success()
    assert b.state == "closed"
    assert b.allow() is True


def test_probe_failure_reopens_for_another_full_reset_timeout():
    clock = FakeClock()
    b = breaker(clock)
    trip(b)
    clock.now = 10.0
    assert b.allow()
    b.record_failure()
    assert b.state == "open"
    clock.now = 19.0
    assert b.allow() is False
    clock.now = 20.0
    assert b.allow() is True


def test_a_released_probe_lets_the_next_attempt_probe_again():
    clock = FakeClock()
    b = breaker(clock)
    trip(b)
    clock.now = 10.0
    assert b.allow()
    b.release_probe()
    assert b.state == "half-open"
    assert b.allow() is True


def test_release_probe_does_nothing_when_closed():
    clock = FakeClock()
    b = breaker(clock)
    b.release_probe()
    assert b.state == "closed"
    assert b.allow() is True


def test_each_state_change_logs_one_warn_line(caplog):
    clock = FakeClock()
    b = breaker(clock)
    with caplog.at_level(logging.WARNING, logger="notifications.resilience"):
        trip(b)
        clock.now = 10.0
        assert b.allow()
        b.record_success()
    warns = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert len(warns) == 3
    assert "open" in warns[0].getMessage()
    assert "half-open" in warns[1].getMessage()
    assert "closed" in warns[2].getMessage()


# --- retry ---------------------------------------------------------------------------------------


class UpperBoundRng:
    def uniform(self, low, high):
        return high


def recorder():
    delays: list[float] = []

    async def sleep(seconds):
        delays.append(seconds)

    return delays, sleep


class Retryable(Exception):
    pass


class Fatal(Exception):
    pass


async def test_retries_until_success_with_backoff_bounds():
    clock = FakeClock()
    delays, sleep = recorder()
    calls = []

    async def attempt():
        calls.append(1)
        if len(calls) < 3:
            raise Retryable()
        return "ok"

    result = await retry_async(
        attempt, attempts=3, deadline=100.0, is_retryable=lambda e: isinstance(e, Retryable),
        rng=UpperBoundRng(), sleep=sleep, clock=clock,
    )
    assert result == "ok"
    assert len(calls) == 3
    assert delays == [0.05, 0.1]


async def test_backoff_is_capped():
    clock = FakeClock()
    delays, sleep = recorder()

    async def attempt():
        raise Retryable()

    with pytest.raises(Retryable):
        await retry_async(
            attempt, attempts=6, deadline=1000.0, is_retryable=lambda e: True,
            rng=UpperBoundRng(), sleep=sleep, clock=clock,
        )
    assert delays == [0.05, 0.1, 0.2, 0.4, 0.4]


async def test_full_jitter_stays_within_bounds():
    clock = FakeClock()
    delays, sleep = recorder()

    async def attempt():
        raise Retryable()

    with pytest.raises(Retryable):
        await retry_async(
            attempt, attempts=3, deadline=100.0, is_retryable=lambda e: True,
            rng=random.Random(7), sleep=sleep, clock=clock,
        )
    assert len(delays) == 2
    assert 0 <= delays[0] <= 0.05 and 0 <= delays[1] <= 0.1


async def test_attempts_are_bounded_and_the_last_error_is_raised():
    clock = FakeClock()
    _, sleep = recorder()
    calls = []

    async def attempt():
        calls.append(1)
        raise Retryable(len(calls))

    with pytest.raises(Retryable) as exc:
        await retry_async(
            attempt, attempts=3, deadline=100.0, is_retryable=lambda e: True,
            rng=UpperBoundRng(), sleep=sleep, clock=clock,
        )
    assert len(calls) == 3
    assert exc.value.args == (3,)


async def test_non_retryable_errors_are_not_retried():
    clock = FakeClock()
    _, sleep = recorder()
    calls = []

    async def attempt():
        calls.append(1)
        raise Fatal()

    with pytest.raises(Fatal):
        await retry_async(
            attempt, attempts=3, deadline=100.0, is_retryable=lambda e: isinstance(e, Retryable),
            rng=UpperBoundRng(), sleep=sleep, clock=clock,
        )
    assert len(calls) == 1


async def test_the_overall_deadline_is_respected():
    clock = FakeClock()
    delays, sleep = recorder()
    calls = []

    async def attempt():
        calls.append(1)
        clock.now += 0.6
        raise Retryable()

    with pytest.raises(Retryable):
        await retry_async(
            attempt, attempts=3, deadline=1.0, is_retryable=lambda e: True,
            rng=UpperBoundRng(), sleep=sleep, clock=clock,
        )
    # First failure at 0.6 s: a 0.05 s pause still fits. Second failure at 1.25 s: past the deadline.
    assert len(calls) == 2
    assert delays == [0.05]
