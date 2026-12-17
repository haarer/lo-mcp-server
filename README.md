# lo-mcp-server

An MCP (Model Context Protocol) server for **LibreOffice**, exposing Writer and
Calc document automation as explicit MCP tools. Built as a **small in-process
Java core plus hot-reloaded Groovy scripts** that define the tool surface — the
architecture of [cameo-saf-mcp-server](../cameo-saf-mcp-server) re-applied to
LibreOffice. It is a sister project to
[mcp-libre](https://github.com/haarer/mcp-libre) (same goal, different
architecture); see `MIGRATION-from-mcp-libre.md` to move off it.

The extension loads **inside LibreOffice's own JVM** as a Java UNO component and
binds a real MCP server (Streamable HTTP) to `127.0.0.1:18765`. Every tool call
is marshalled onto LibreOffice's single office/UI thread, so the document model
is touched thread-safely (the defect class that plagues mcp-libre's
Python-in-LibreOffice bridge).

## Why this architecture

| | mcp-libre | lo-mcp-server |
|---|---|---|
| MCP server | external Python FastMCP proxy over a custom in-LO HTTP API | real MCP server in-process (hand-written JSON-RPC, no SDK) |
| Script layer | Python (Script-Fu provider inside LO) | Groovy scripts run by the Java2 loader (no scripting provider needed) |
| Tool surface | 10 consolidated tools with an `action` selector | 50 explicit, self-describing tools |
| UNO thread-safety | UNO called from an HTTP worker thread (crash-prone) | every call marshalled to the office thread + watchdog |
| Auth | none, CORS `*` | bearer token, loopback-only bind |
| Lifecycle | menu start/stop/restart | auto-boots on LibreOffice start (Jobs `OnStartApp`) |

`PLAN.md` carries the full decision log, risk register, and the M0/M-A0 spikes
that proved each mechanism headless.

## Requirements

- LibreOffice (built/tested on Arch `libreoffice-fresh`, LO 26.8, headless). The
  build needs LO's ODK jars from `program/classes/libreoffice.jar`.
- A JDK (Java 21+ to run; `build.sh` compiles with `--release 17`).

## Build

```sh
./build.sh
```

Plain `javac`/`jar`/`zip` — no Gradle, no network at build time. Vendored Groovy
5.0.0 and Jackson 2.21 (in `vendor/`) are unpacked into a self-contained fat jar
so the build is reproducible; LO's ODK jar is compile-only (provided at runtime).
Produces:

- `build/libs/lo-mcp-core.jar` — fat jar, with the `RegistrationClassName` +
  `UNO-Type-Path` manifest attributes LO's Java2 loader requires.
- `build/libs/lo-mcp-server-0.1.0.oxt` — the LibreOffice extension (jar +
  Groovy scripts + Jobs/Addons/ProtocolHandler config).

## Install

```sh
./install.sh            # build + deploy the .oxt into the shared system context
./install.sh --user     # same, but into the current user's profile only
./install.sh --no-build # deploy an already-built .oxt (combine with either)
```

This runs `unopkg add --shared` (root/system context, so any profile — including
a fresh headless one — auto-loads it). **Close LibreOffice first**; `unopkg`
must not run while an instance is live. After install, launching LibreOffice
auto-starts the MCP server on `:18765` — no menu click, no macro.

Start a headless instance directly:

```sh
soffice --headless --norestore --nofirststartwizard \
  -env:UserInstallation=file:///tmp/lo-mcp-profile
```

### From a downloaded release package (no build)

GitHub Releases carry a prebuilt `lo-mcp-server-<version>.oxt`. Install it with
no build and no repo checkout:

- **GUI:** Tools ▸ Extension Manager… ▸ Add… → pick the `.oxt` → restart
  LibreOffice. Installs into your user profile.
- **CLI, current user:** (LibreOffice closed)
  ```sh
  unopkg add -f ~/Downloads/lo-mcp-server-0.1.0.oxt
  unopkg list | grep com.haarer.lo.mcpserver    # verify
  ```
- **CLI, system-wide (all users):** as root, `unopkg add --shared -f <file>`
  (what `install.sh` does).
- **For a specific desktop user** (e.g. as root, targeting their profile):
  ```sh
  sudo -iu <user> -- unopkg add -f /abs/path/lo-mcp-server-0.1.0.oxt
  ```
  The `--user`-style install lands in that user's
  `~/.config/libreoffice/*/user/uno_packages/`.

Do not run `unopkg` while LibreOffice is open (it stages a bad copy). The
bearer token is per OS user: the installing user gets a fresh
`~/.config/com.lo.mcpserver/.token` on first start — copy that file for the
MCP client. Remove again with `unopkg remove com.haarer.lo.mcpserver`
(add `--shared` for a system-wide install).

## Use

- **MCP endpoint:** `http://127.0.0.1:18765/mcp` (Streamable HTTP),
  `Authorization: Bearer <token>`.
- **Token:** auto-generated on first boot at
  `~/.config/com.lo.mcpserver/.token` (copy it into your MCP client config).
  Disable auth only with `-Dlo.mcp.server.auth=false` (not recommended).
- **Health:** `GET http://127.0.0.1:18765/health` (no auth; liveness).
- **Status page:** `GET http://127.0.0.1:18765/admin`, or the **MCP Server** menu
  that appears in the LibreOffice menu bar after install → **Show Server Status**.
- **Resource:** `lo-mcp://status`.

## Build a client connection (any MCP client over HTTP)

Point it at the endpoint with the bearer token. Example handshake:

```sh
T=$(cat ~/.config/com.lo.mcpserver/.token)
curl -s -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  http://127.0.0.1:18765/mcp \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}'
```

## Tool surface (50 tools)

Explicit tools grouped by family (the subdirectory under `scripts/` *is* the
family). Read-only tools have no `write` flag; write-tier tools answer
`write-busy` under concurrent writes (single office thread).

| Family | Tools |
|---|---|
| core | `echo`, `echo_write` |
| document | `create_document`, `get_document_info`, `list_documents`, `save_document`, `export_document` |
| writer | `get_text_content`, `get_paragraph_count`, `get_document_outline`, `get_paragraph`, `get_paragraphs_range`, `insert_text`, `format_text`, `goto_paragraph`, `goto_position`, `get_cursor_position`, `get_context_around_cursor`, `select_paragraph`, `select_text_range`, `delete_selection`, `replace_selection`, `find_text`, `find_and_replace`, `find_and_replace_all`, `list_paragraph_styles`, `get_style_properties`, `format_paragraph`, `create_paragraph_style`, `edit_paragraph_style`, `delete_paragraph_style`, `get_comments`, `add_comment`, `get_track_changes_status`, `set_track_changes`, `get_tracked_changes`, `accept_tracked_change`, `reject_tracked_change`, `accept_all_changes`, `reject_all_changes` |
| calc | `get_cell_value`, `set_cell_value`, `get_cell_range`, `set_cell_range`, `format_cell_range`, `merge_cells`, `list_sheets`, `rename_sheet`, `duplicate_sheet`, `delete_sheet` |

Headline feature: `get_paragraph` returns **`visible_content`** — the paragraph
text with tracked deletions removed (what the document reads as once changes are
accepted) — track-changes-aware, and `find_text` skips text inside recorded
deletions.

## Hot-reload (no restart)

The scanner re-reads `scripts/**/*.groovy` every 2s and atomically swaps the
tool set; MCP sessions survive the swap. Edit a script and the running server
picks it up within ~2s. To deploy a script tree into the installed extension
without re-packaging:

```sh
./deploy-scripts.sh
```

## Tests

```sh
./test/run.sh          # offline gates + live pytest against a real headless LO
./test/run.sh offline  # offline only (no LibreOffice)
./test/run.sh live     # live pytest only (needs the .oxt already built)
```

- **Offline gates** (no LibreOffice): `test/com/.../OfflineTest.groovy` (Java
  core: scanner + JSON schema + JSON-RPC over a pass-through marshaller) and
  `SurfaceGate.groovy` (the whole Groovy surface parses and every family's tools
  are discovered — a silent drop cannot hide).
- **Live `pytest`** (`test/.venv`): launches a fresh-profile headless LibreOffice
  that auto-boots the installed `.oxt`, drives the MCP HTTP endpoint, and tears
  down cleanly. Modules: `test_surface.py` (functional parity), `test_mcp.py`
  (protocol conformance), `test_concurrency.py` (parallel office-thread reads),
  `test_watchdog.py` (office-thread watchdog + recovery). Headless; no Xvfb.

## Configuration

The server boots inside LibreOffice's JVM before any client connects, so
per-instance settings are passed to that JVM via `JAVA_TOOL_OPTIONS` (the only
channel that reaches the boot job):

| Property | Default | Meaning |
|---|---|---|
| `lo.mcp.port` | `18765` | HTTP port (loopback) |
| `lo.mcp.host` | `127.0.0.1` | bind host (keep loopback) |
| `lo.mcp.scripts` | next to the jar | scripts dir |
| `lo.mcp.call.timeout.ms` | `15000` | per-call office-thread watchdog bound |
| `lo.mcp.server.auth` | `true` | bearer-token auth |

```sh
JAVA_TOOL_OPTIONS="-Dlo.mcp.port=18770 -Dlo.mcp.call.timeout.ms=5000" \
  soffice --headless --norestore -env:UserInstallation=file:///tmp/x
```

## Layout

```text
src/com/haarer/lomcp/      Java core (transport, protocol, scanner, dispatch, boot)
  dispatch/                Marshaller seam: OfficeDispatcher (AsyncCallback) + DirectMarshaller
  handlers/, protocol/     GroovyScriptScanner, McpTool annotations, McpProtocolHandler
scripts/                   Groovy tool surface, one dir per family (+ lib/ helpers)
package/                   .oxt packaging: lo-mcp.components, jobs.xcu, Addons.xcu,
                           ProtocolHandler.xcu, description.xml, manifest.xml
test/                      run.sh, lo_harness.py, pytest suite, offline gates
```

## Architecture in one paragraph

HTTP worker threads (transport, protocol) never touch UNO. A tool body (Groovy,
running under the Java2 loader's classpath inside the LO JVM) is handed to the
`Marshaller`, which posts it to the single office/UI thread via
`com.sun.star.awt.AsyncCallback.addCallback` and awaits the result with a bounded
watchdog; a wedged document returns a structured `office-timeout` to the caller
instead of hanging the request. The callback object must `extend WeakBase` for
the UNO bridge to accept it. See `PLAN.md` (R1, the M0 spike) and the
`libreoffice-uno-java-bridge` skill for the hard-won details.

## Troubleshooting

- **`soffice` hangs on launch, no output** — a stale profile lock. `rm
  <UserInstallation>/.lock` (e.g. `rm /tmp/lo-mcp-profile/.lock`) or start with a
  fresh `-env:UserInstallation`.
- **Server not up after launch** — confirm the extension installed:
  `unopkg list --shared | grep com.haarer.lo.mcpserver`. Then check the server
  log: `~/.config/com.lo.mcpserver/lo-mcp.log` (look for `lo-mcp-server ready`).
- **401 from the endpoint** — wrong or missing bearer token; the token file is
  rewritten only when absent.
- **`unopkg add` printed nothing** — expected when already installed; verify with
  `unopkg list --shared`.

## Status

Milestones M0–M4 complete (spike, Java core, Groovy surface, packaging,
validation) against a single LibreOffice version. See `PLAN.md` §9. Known open
risk: UNO API drift across LibreOffice versions (only one version exercised).
