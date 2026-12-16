"""Concurrency: the office thread serializes UNO, but the transport + dispatcher
must serve many concurrent HTTP callers without error or cross-talk (M1 proved
6/6; this pins it in the suite). All calls are independent office-thread reads on
one shared instance; each reader opens its own MCP session so this exercises the
HTTP worker pool + dispatcher queue, not just one connection."""
import concurrent.futures as cf
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import lo_harness as H  # noqa: E402

PORT = 18765


def _reader(idx):
    c = H.McpClient(PORT)
    c.initialize()
    return idx, c.call("list_sheets", {})


def test_parallel_reads(live):
    # 'live' fixture guarantees the shared instance is up.
    live.call("create_document", {"type": "calc"})
    n = 8
    with cf.ThreadPoolExecutor(max_workers=n) as ex:
        results = list(ex.map(_reader, range(n)))
    assert len(results) == n
    for idx, r in results:
        assert r.get("sheets"), (idx, r)
