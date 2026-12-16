"""Office-thread watchdog (SessionGuard analogue). The watchdog instance runs
the fixture scripts with lo.mcp.call.timeout.ms=2000, so a tool that blocks the
office thread past the bound returns a structured office-timeout to the CALLER
while the office keeps running the task; the queue is not starved once the
wedged task drains (proves the M0/M4 'clear armed first' recovery invariant).

Tests are order-independent: wd_ping has a generous client timeout, so even if
it runs while a prior wd_sleep is still draining, it simply waits and succeeds.
"""
import time

BOUND_MS = 2000


def test_call_timeout_propagates(watchdog_client):
    # JAVA_TOOL_OPTIONS -D reaches the in-JVM BootJob (the only knob that does).
    ok, body = watchdog_client.tool("wd_ping", {})
    assert not ok, body
    assert body.get("callTimeout") == str(BOUND_MS), body


def test_watchdog_trips_bounded_then_recovers(watchdog_client):
    # 1) a tool blocking the office thread past the bound is bounded, not fatal.
    t0 = time.time()
    ok, body = watchdog_client.tool("wd_sleep", {"ms": BOUND_MS * 3})
    elapsed = time.time() - t0
    assert ok, body
    assert "office-timeout" in str(body.get("error", "")), body
    # caller freed at ~the bound, NOT at the full sleep duration (no hang).
    assert elapsed < BOUND_MS / 1000.0 + 1.5, f"not bounded: {elapsed:.1f}s"

    # 2) the office thread recovers once the wedged task drains (no starvation).
    time.sleep(BOUND_MS * 3 / 1000.0)  # let the office finish the abandoned sleep
    for _ in range(3):
        ok, body = watchdog_client.tool("wd_ping", {})
        assert not ok, f"office thread did not recover: {body}"
        assert body.get("ok") is True, body
