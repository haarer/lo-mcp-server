# Migrating from mcp-libre to lo-mcp-server

lo-mcp-server is a sister project to [mcp-libre](https://github.com/haarer/mcp-libre):
same goal (MCP-driven LibreOffice document automation), deliberately different
architecture. This file is the port guide for an existing mcp-libre client.

## What changed (the parts that touch you)

| | mcp-libre | lo-mcp-server |
|---|---|---|
| Process | Python FastMCP proxy (stdio) → custom HTTP API inside LibreOffice | single MCP server **in-process** (Streamable HTTP) |
| Transport to client | **stdio** (FastMCP) | **Streamable HTTP** at `http://127.0.0.1:18765/mcp` |
| Tool shape | 10 tools, each with an `action` string selector | 50 explicit tools, no `action` selector |
| Auth | none; CORS `*` | bearer token (`~/.config/com.lo.mcpserver/.token`); loopback bind |
| Start/stop | menu: Start / Stop / Restart MCP Server | auto-boots on LibreOffice start; no start/stop tool |
| Python on the client | required (FastMCP) | none (plain HTTP/JSON) |

Three things any client must adjust: **the connection** (HTTP + token instead of
stdio), **the call shape** (per-action tool instead of `{tool, action}`), and
**no more server-control tools** (the server is always running).

## Connection

```jsonc
// MCP client config (Streamable HTTP)
{
  "url": "http://127.0.0.1:18765/mcp",
  "headers": { "Authorization": "Bearer <token>" }
}
```

`<token>` is the file `~/.config/com.lo.mcpserver/.token` (created on first
boot). With stdio-only clients (e.g. a launcher that only speaks stdio) run a
small stdio↔HTTP shim; most MCP clients speak HTTP natively.

## Tool mapping: `tool(action=…)` → explicit tool

mcp-libre consolidated each area into one tool chosen by `action`. Each action
below becomes its own tool here.

### `document(action, doc_type, …)`

| mcp-libre | lo-mcp-server |
|---|---|
| `document(create)` | `create_document` |
| `document(info)` | `get_document_info` |
| `document(list)` | `list_documents` |
| `document(content)` | `get_text_content` |
| `document(status)` | `get_track_changes_status` |
| `document(styles)` | `list_paragraph_styles` |
| `document(style_properties)` | `get_style_properties` |
| `document(create_style)` | `create_paragraph_style` |
| `document(edit_style)` | `edit_paragraph_style` |
| `document(delete_style)` | `delete_paragraph_style` |

### `structure(action, n, start, end)`

| mcp-libre | lo-mcp-server |
|---|---|
| `structure(outline)` | `get_document_outline` |
| `structure(paragraph, n)` | `get_paragraph` |
| `structure(range, start, end)` | `get_paragraphs_range` |
| `structure(count)` | `get_paragraph_count` |

### `cursor(action, n, char_pos, chars)`

| mcp-libre | lo-mcp-server |
|---|---|
| `cursor(goto_paragraph, n)` | `goto_paragraph` |
| `cursor(goto_position, char_pos)` | `goto_position` |
| `cursor(position)` | `get_cursor_position` |
| `cursor(context, chars)` | `get_context_around_cursor` |

### `selection(action, n, start, end, text)`

| mcp-libre | lo-mcp-server |
|---|---|
| `selection(paragraph, n)` | `select_paragraph` |
| `selection(range, start, end)` | `select_text_range` |
| `selection(delete)` | `delete_selection` |
| `selection(replace, text)` | `replace_selection` |

### `search(action, query, old, new)`

| mcp-libre | lo-mcp-server |
|---|---|
| `search(find, query)` | `find_text` |
| `search(replace, old, new)` | `find_and_replace` |
| `search(replace_all, old, new)` | `find_and_replace_all` |

### `track_changes(action, index, show)`

| mcp-libre | lo-mcp-server |
|---|---|
| `track_changes(status)` | `get_track_changes_status` |
| `track_changes(enable)` / `track_changes(disable)` | `set_track_changes` (`enabled` true/false) |
| `track_changes(list)` | `get_tracked_changes` |
| `track_changes(accept, index)` | `accept_tracked_change` |
| `track_changes(reject, index)` | `reject_tracked_change` |
| `track_changes(accept_all)` | `accept_all_changes` |
| `track_changes(reject_all)` | `reject_all_changes` |

### `comments(action, text, author)`

| mcp-libre | lo-mcp-server |
|---|---|
| `comments(list)` | `get_comments` |
| `comments(add, text, author)` | `add_comment` |

### `save(action, file_path, export_format)`

| mcp-libre | lo-mcp-server |
|---|---|
| `save(save, file_path?)` | `save_document` |
| `save(export, file_path, export_format)` | `export_document` |

### `text(action, content, bold, italic, …)`

| mcp-libre | lo-mcp-server |
|---|---|
| `text(insert, content)` | `insert_text` |
| `text(format, bold, italic, underline, font_size, font_name)` | `format_text` |
| `text(style, …)` | `format_paragraph` |

### `spreadsheet(action, sheet_name, cell_address, …)`

| mcp-libre | lo-mcp-server |
|---|---|
| `spreadsheet(list_sheets)` | `list_sheets` |
| `spreadsheet(get_cell, cell_address, sheet_name)` | `get_cell_value` |
| `spreadsheet(set_cell, cell_address, value, sheet_name)` | `set_cell_value` |
| `spreadsheet(get_range, …)` | `get_cell_range` |
| `spreadsheet(set_range, …)` | `set_cell_range` |
| `spreadsheet(format_range, …)` | `format_cell_range` |
| `spreadsheet(merge, …)` | `merge_cells` |
| `spreadsheet(rename, …)` | `rename_sheet` |
| `spreadsheet(duplicate, …)` | `duplicate_sheet` |
| `spreadsheet(delete, …)` | `delete_sheet` |

## Tools here with no mcp-libre equivalent

- `echo`, `echo_write` — pipeline liveness / write-gate probe (core).
- `create_document` also accepts `type: impress | draw` (mcp-libre focused on
  writer/calc).

## Removed on purpose (no replacement)

- **Server start/stop/restart and "show status" as MCP tools.** The server
  auto-starts with LibreOffice (Jobs `OnStartApp`) and cannot be stopped from the
  surface. Status is `GET /admin`, the `lo-mcp://status` resource, or the
  **MCP Server** menu that appears in the LibreOffice menu bar after install
  (**Show Server Status**). Remove any client logic that starts the server first
  — connect directly.

## Semantic notes (behavior is intentionally not identical)

- **Track-changes-aware reads.** `find_text` skips text inside recorded
  deletions, and `get_paragraph` adds a `visible_content` field (text with
  tracked deletions removed) that mcp-libre computed differently. Over the Java/UNO
  bridge the redline objects can't be range-compared the way mcp-libre's Python
  did, so this is computed from the `TextPortionType=="Redline"` marker portions;
  for single-line deletions the result matches, for pathological multi-region
  cases it is a documented heuristic. Read `visible_content` instead of diffing
  yourself.
- **Concurrency.** Write-tier tools answer `write-busy` if another write is in
  flight (single office thread) — retry, don't assume a lost write. All UNO is
  marshalled to one thread, so calls are serialized, not concurrent.
- **Positioning indices.** Paragraph indices are **1-indexed**; character offsets
  are **0-indexed** (`select_text_range`, `insert_text` position,
  `goto_position`). Same convention mcp-libre used for char offsets.
- **Export.** `export_document` takes an explicit `file_path`; verify the file on
  disk after the call succeeds.

## Checklist for a client port

1. Switch transport: stdio → Streamable HTTP `:18765/mcp`, add the bearer token.
2. Replace every `{tool: X, action: Y}` call with the mapped tool above (drop the
   `action` argument).
3. Delete server-control calls (start/stop/restart); connect directly.
4. Re-verify any code that read track-changes content; prefer `visible_content`.
5. Treat `write-busy` as "retry", not "failed".
