"""MCP protocol-level conformance (no MCP SDK on the wire to compare against;
these pin the hand-written subset the client relies on)."""
import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import lo_harness as H  # noqa: E402,F401


def test_initialize_handshake(live):
    assert live.sid is not None, "session id issued on initialize"


def test_tools_list_schema(live):
    tools = live.list_tools()
    assert len(tools) >= 50, f"expected the full surface, got {len(tools)}"
    for t in tools:
        assert t.get("name"), t
        assert t.get("description") is not None, t
        schema = t.get("inputSchema")
        assert schema and schema.get("type") == "object", (t.get("name"), schema)
    names = {t["name"] for t in tools}
    for required in ("echo", "create_document", "get_text_content", "set_cell_value",
                     "get_tracked_changes", "export_document"):
        assert required in names, f"missing tool {required}"


def test_resources_list(live):
    status, body = live._req("resources/list", {})
    assert status == 200
    uris = {r["uri"] for r in body["result"]["resources"]}
    assert "lo-mcp://status" in uris


def test_unauthenticated_rejected(live):
    # the /mcp endpoint is Bearer-gated (R12); no token must be 401.
    assert live.unauth() == 401
    assert live.unauth("tools/call", {"name": "echo", "arguments": {}}) == 401
