"""Shared fixtures: one deploy step + one shared live instance + one
watchdog instance for the whole pytest session. Two soffice launches total,
so the suite stays fast; each test still creates its own document so order
within a file doesn't matter (everything runs on one office thread anyway).
"""
import os
import sys

import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import lo_harness as H  # noqa: E402

LIVE_PORT = 18765
WD_PORT = 18767
LIVE_PROFILE = "/tmp/m4-live"
WD_PROFILE = "/tmp/m4-wd"
WD_CALL_TIMEOUT_MS = 2000


@pytest.fixture(scope="session", autouse=True)
def deployed():
    """Deploy the built .oxt into the shared context once per run (kills any
    leftover live soffice first — unopkg must not run concurrently with one)."""
    if not os.environ.get("LO_MCP_SKIP_DEPLOY") == "1":
        H.deploy_oxt()


@pytest.fixture(scope="session")
def live(deployed):
    """Shared headless instance with the production scripts on the default port."""
    proc = H.launch_lo(LIVE_PORT, LIVE_PROFILE, scripts=H.SCRIPTS)
    c = H.McpClient(LIVE_PORT)
    assert c.initialize(), "live instance did not open an MCP session"
    yield c
    H.stop_lo(proc, LIVE_PROFILE)


@pytest.fixture(scope="session")
def watchdog_client(deployed):
    """Isolated instance with the watchdog fixture scripts and a short
    (WD_CALL_TIMEOUT_MS) office-thread bound, so a blocking tool trips the
    caller-side watchdog without a 15s wait."""
    proc = H.launch_lo(
        WD_PORT, WD_PROFILE,
        scripts=H.FIXTURE_SCRIPTS,
        props={"lo.mcp.call.timeout.ms": WD_CALL_TIMEOUT_MS},
    )
    c = H.McpClient(WD_PORT)
    assert c.initialize(), "watchdog instance did not open an MCP session"
    yield c
    H.stop_lo(proc, WD_PROFILE)
