"""Live functional parity vs mcp-libre (ported from test/live_m2.py).

Each test creates its own document, so tests are order-independent within a
file; all share one session-scoped office instance (one office thread)."""
import json
import os
import re
import sys
import time

import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))


def _await_active(live, created, timeout=10.0):
    """Block until the desktop's *current component* is the document just
    created, identified by (type, title) — Untitled N is unique per module.

    create_document returns as soon as the model loads; frame activation (what
    every doc tool resolves through requireDoc -> currentComponent) lands a
    moment later. Without this wait, the first tool call after create can race
    the activation and hit the previous test's document (observed flake:
    insert landed in one doc, select read the fresh empty one)."""
    want = (created.get("type"), created.get("title"))
    assert want[1], f"created doc has no title: {created}"
    deadline = time.time() + timeout
    while time.time() < deadline:
        info = live.call("get_document_info", {})
        if (info.get("type"), info.get("title")) == want:
            return
        time.sleep(0.05)
    raise AssertionError(f"created doc {want} never became the active document")


def _writer(live):
    r = live.call("create_document", {"type": "writer"})
    assert r.get("success") and r.get("type") == "writer", r
    _await_active(live, r)
    return r


def _calc(live):
    r = live.call("create_document", {"type": "calc"})
    assert r.get("success") and r.get("type") == "calc", r
    _await_active(live, r)
    return r


# ---------------- writer core ----------------

def test_create_and_info(live):
    _writer(live)
    r = live.call("get_document_info", {})
    assert r.get("type") == "writer", r


def test_insert_and_read(live):
    _writer(live)
    r = live.call("insert_text", {"text": "Hello DELME world"})
    assert r.get("success"), r
    r = live.call("get_text_content", {})
    assert "Hello DELME world" in json.dumps(r), r
    r = live.call("get_paragraph_count", {})
    assert r.get("paragraph_count") == 1, r


def test_selection_and_cursor(live):
    _writer(live)
    live.call("insert_text", {"text": "Hello DELME world"})
    r = live.call("select_text_range", {"start": 6, "end": 11})
    assert r.get("success") and r.get("selected_text") == "DELME", r
    r = live.call("get_cursor_position", {})
    assert "paragraph" in r, r


def test_format_text_bold(live):
    _writer(live)
    live.call("insert_text", {"text": "Hello DELME world"})
    live.call("select_text_range", {"start": 6, "end": 11})
    r = live.call("format_text", {"bold": True})
    assert r.get("success"), r


def test_find_text(live):
    _writer(live)
    live.call("insert_text", {"text": "Hello DELME world"})
    r = live.call("find_text", {"query": "DELME"})
    assert r.get("count") == 1, r


# ---------------- headline: track changes + visible_content ----------------

def _tracked_delete(live):
    """Set up 'Hello DELME world', record a tracked delete of 'DELME'."""
    _writer(live)
    live.call("insert_text", {"text": "Hello DELME world"})
    r = live.call("set_track_changes", {"enabled": True})
    assert r.get("recording") is True, r
    r = live.call("select_text_range", {"start": 6, "end": 11})
    assert r.get("success"), r
    r = live.call("delete_selection", {})
    assert r.get("success") and "DELME" in json.dumps(r), r
    return r


def test_tracked_change_recorded(live):
    _tracked_delete(live)
    r = live.call("get_tracked_changes", {})
    dels = [c for c in r.get("changes", []) if c.get("type") == "delete"]
    assert len(dels) >= 1, r


def test_visible_content_excludes_delete(live):
    _tracked_delete(live)
    p = live.call("get_paragraph", {"paragraph": 1})
    assert "DELME" in (p.get("content") or ""), p          # raw keeps deleted text
    assert "visible_content" in p, p
    vc = p.get("visible_content") or ""
    assert "DELME" not in vc, vc
    assert re.sub(r"\s+", " ", vc.strip()) == "Hello world", vc


def test_accept_all_changes(live):
    _tracked_delete(live)
    r = live.call("accept_all_changes", {})
    assert r.get("accepted_count", 0) >= 1, r
    p = live.call("get_paragraph", {"paragraph": 1})
    assert "DELME" not in (p.get("content") or ""), p


# ---------------- comments ----------------

def test_add_and_get_comments(live):
    _writer(live)
    live.call("insert_text", {"text": "Hello DELME world"})
    live.call("select_text_range", {"start": 6, "end": 11})
    r = live.call("add_comment", {"text": "a note", "author": "tester"})
    assert r.get("success"), r
    r = live.call("get_comments", {})
    assert "a note" in json.dumps(r), r


# ---------------- calc ----------------

def test_calc_set_get_cell(live):
    _calc(live)
    r = live.call("set_cell_value", {"address": "A1", "value": "42"})
    assert r.get("success"), r
    r = live.call("get_cell_value", {"address": "A1"})
    assert str(r.get("value")) in ("42", "42.0"), r


def test_calc_cell_range(live):
    _calc(live)
    r = live.call("set_cell_range", {"address": "C1", "data": [["x", "y"], ["1", "2"]]})
    assert r.get("success"), r
    r = live.call("get_cell_range", {"address": "C1:D2"})
    assert "x" in json.dumps(r), r


def test_calc_list_sheets_and_info(live):
    _calc(live)
    r = live.call("list_sheets", {})
    assert r.get("sheets"), r
    r = live.call("get_document_info", {})
    assert "sheet_count" in r, r


# ---------------- export ----------------

def test_export_pdf(live):
    _writer(live)
    live.call("insert_text", {"text": "Hello DELME world"})
    out = "/tmp/m4_export.pdf"
    if os.path.exists(out):
        os.remove(out)
    r = live.call("export_document", {"format": "pdf", "file_path": out})
    assert r.get("success"), r
    assert os.path.isfile(out) and os.path.getsize(out) > 1000, out
