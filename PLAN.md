# lo-mcp-server — Architecture Plan

Sister project to **mcp-libre**: an MCP server that drives LibreOffice documents,
rebuilt on the **cameo-saf-mcp-server** architecture (small in-process Java core +
hot-reloaded Groovy scripts that define the MCP tool surface) instead of the
Python-in-LibreOffice bridge mcp-libre uses today.

Status: **PLAN ONLY — nothing implemented.** For review.
Author: omp. Date: 2026-12-15.
Reference repos: `../mcp-libre` (behaviour to reproduce), `../cameo-saf-mcp-server`
(architecture to mirror).

---

## 1. Goal

Provide an MCP server that lets AI agents create/read/edit LibreOffice Writer,
Calc, Impress and Draw documents — the functional surface of mcp-libre — but with:

- the **tool surface defined in Groovy scripts** (annotation-driven, hot-reloaded, no
  restart), and
- a **small hand-written Java core** (MCP JSON-RPC, Streamable-HTTP transport, auth,
  Groovy scanner) with **no external MCP SDK**, exactly as cameo-saf does,
- and, unlike mcp-libre, a **principled threading model** that stops LibreOffice
  crashing/hanging (mcp-libre's dominant failure mode — see §4).

What "basically the same" means concretely is the 10 consolidated tool groups
mcp-libre ships today (see §6).

---

## 2. Current state of mcp-libre (what we are replacing)

Runtime lives **inside LibreOffice's bundled Python** via the Python-Scripting
provider, plus an optional external stdio bridge.

```tree
mcp-libre/
├── plugin/pythonpath/            # runs INSIDE LibreOffice (bundled python + UNO)
│   ├── registration.py   (185)   # UNO ProtocolHandler; auto-starts the HTTP server on load
│   ├── ai_interface.py   (261)   # stdlib http.server glue, thread per request
│   ├── mcp_server.py    (1206)   # tool registry (python dicts) + handlers
│   └── uno_bridge.py    (2808)   # 2.8k-line UNO API wrapper  ← the real engine
├── libreoffice_mcp_server.py     # FastMCP stdio<->HTTP bridge for Claude/agents
├── src/, tests/, docs/, examples/
```

Pipeline today: `agent --stdio--> FastMCP bridge --HTTP:8765--> in-LO python --UNO--> doc`.

Facts gathered:
- **HTTP handler threads call UNO directly.** `ai_interface.py` starts a
  `socketserver.TCPServer` in a background daemon thread; its handler calls
  `mcp_server` handlers that call `uno_bridge` UNO methods. UNO/VCL is strictly
  single-threaded (§4). This is the architectural defect to fix.
- **Auto-start on extension load** (`registration.py` `_start_server()` at import),
  port 8765, no auth, no token.
- **Headline feature:** Track-Changes-aware read/search (`visible_content`,
  skips tracked deletions). Must be preserved.
- Calc support is thin (added last few commits: ranges, bulk format, merge, sheets).
- The Windows handoff (`HANDOFF_DOCUMENT.md`) and `KNOWN_ISSUES_AND_ROADMAP.md`
  document reliability pain — symptoms of the threading problem, not isolated bugs.

---

## 3. Architecture to mirror: cameo-saf-mcp-server

Verified from source:

```tree
cameo-saf-mcp-server/
├── src/com/haarer/saf/mcpserver/        # ~5.7k LOC Java, runs INSIDE the host JVM
│   ├── StreamableMcpTransportProvider   # com.sun.net.httpserver.HttpServer, /mcp
│   ├── protocol/McpProtocolHandler      # JSON-RPC 2.0: initialize, tools/list|call, resources/list|read
│   ├── protocol/McpSession              # session + enabled-tool filter + call counters
│   ├── handlers/GroovyScriptScanner     # GroovyClassLoader, mtime poll every 2s, hot swap
│   ├── handlers/McpTool / McpToolArgument / McpResource   # annotations (RUNTIME, on methods)
│   ├── handlers/SessionGuard            # watchdog: a hung write can't wedge the global session
│   └── TokenManager                     # bearer token, persisted ~/.config/.../.token
└── scripts/<family>/*.groovy            # @McpTool methods = the whole tool surface (hot reload)
```

Key properties we adopt:
- **No MCP SDK** — protocol hand-written; avoids JSON/classloader conflicts.
- **`scripts/` subdir == tool family**; scanner derives family from the directory.
- **Hot reload every 2s**, new `GroovyClassLoader` per scan, atomic tool/resource
  swap without dropping MCP sessions.
- **Auth on by default**, loopback bind, bearer token, opt-out flag.
- **Read/write tiering**: writes serialized behind one gate (MagicDraw's
  single-transaction global); reads parallel. `SessionGuard` bounds a hung write.
- **`/admin`** HTML page toggles the enabled-tool set over the same filter as
  `admin_set_enabled_tools`.

The only structural difference for LibreOffice: cameo's host (Cameo) is itself a
Java app, so in-process Java + Groovy with direct API access is trivial. LibreOffice
is a C++/VCL app that *hosts* a JVM for Java extensions — that difference is where
all the real design work and risk live (§4, §7, §8).

---

## 4. The decisive constraint: UNO is single-threaded

LibreOffice's VCL/UNO layer runs on **one office/UI thread under a global mutex
(SolarMutex)**. Confirmed against LO docs and a battle-tested sibling project
(KeithCu/writeragent's `uno-thread-safety.md`), which states outright:

> LibreOffice's VCL/UNO layer is strictly single-threaded. … Concurrent invocation of
> UNO interfaces corrupts internal reference counters and dispatch tables. … A
> background worker thread making a blocking UNO call can take an internal C++ solar
> mutex while LibreOffice's main thread is waiting on the worker, **deadlocking the
> entire office suite without a traceback.**

mcp-libre calls UNO from HTTP handler threads. It mostly works because GIL + a
fast document model hide the race, and that is exactly why its bugs are
"whack-a-mole … no stack traces … timing/doc-size dependent".

**Design rule (the red/blue discipline, made structural):**

```
agent ──HTTP──► HttpServer worker threads   (BLUE: JSON, auth, Groovy eval — never touch UNO)
                      │  OfficeDispatcher.post(task) ── block on Future, bounded timeout
                      ▼
              LibreOffice office/UI thread   (RED: the ONLY place UNO is touched)
                      ▲ AsyncCallback (com.sun.star.awt) posts onto the VCL message queue
```

- Every UNO read **and** write is marshalled to the office thread and executed there.
- One global office-executor gate serialises tool execution (mcp-libre had none).
- **Watchdog + timeout** on every dispatch (the `SessionGuard` analogue). A tool that
  wedges the office thread (modal dialog open, "keep format?" prompt, long dispatch)
  returns a structured `office-busy` / `office-timeout` error instead of hanging the
  suite — mirroring cameo's `SessionStuckException`.
- Groovy scripts get a *pre-marshalled* document/handler as an argument; the script
  body runs **on the office thread**, so the script author never thinks about
  threading — it is correct by construction.

> Spike M0 (below) is the gate on the one open question: which marshal primitive
> reliably fires on the office message queue in both GUI and headless runs.
> Candidate: `com.sun.star.awt.AsyncCallback` (`XRequestCallback.addCallback` →
> `XCallback.call` on the main loop). Fallbacks in §7 R1/R6.

---

## 5. Proposed architecture

```mermaid
flowchart LR
  A["AI agent"] -->|"MCP Streamable-HTTP\n:18765 Bearer"| B
  subgraph LO["LibreOffice process (.oxt Java component, LO's JVM)"]
    B["Java core\nHttpServer + MCP JSON-RPC\nTokenManager + McpSession"]
    B -->|"post(task)"| C["OfficeDispatcher\nsingle gate + watchdog"]
    B -.mtime poll 2s.-> G["GroovyScriptScanner\nGroovyClassLoader"]
    C -->|"unmarshal on office thread"| D["UNO / VCL\nwriter · calc · draw docs"]
    G -->|"@McpTool bodies\n(run on office thread)"| D
  end
  scripts["scripts/<family>/*.groovy\nhot-reload tool surface"] --> G
```

Deployment topology **A (primary, mirrors cameo):** Java core runs **in-process**
inside LibreOffice's JVM as a Java UNO component in the `.oxt`; Groovy scripts run
in that same JVM with direct `XComponentContext`. Topology **B (de-risking fallback):**
the Java core is a **standalone sidecar JVM** that talks to a
`soffice --headless --accept=…` instance over the UNO socket bridge — no dependency
on LO's JRE/Groovy, but UNO-thread guarantee is delegated to the bridge + SolarMutex
and UI/dispatch ops get weaker. Decision D1 (§9).

### Component map (cameo → lo-mcp-server)

| cameo-saf-mcp-server | lo-mcp-server | notes |
|---|---|---|
| `StreamableMcpTransportProvider` (`HttpServer`) | same, hand-written | port, adapt `:18765` |
| `protocol/McpProtocolHandler` | port | JSON-RPC 2.0 subset (MCP 2024-11-05) |
| `protocol/McpSession` | port | enabled-tool filter, call counts |
| `handlers/GroovyScriptScanner` | port | family = subdir, 2s poll, per-scan loader |
| `handlers/McpTool/Argument/Resource` | port | annotation shapes reused |
| `handlers/SessionGuard` (watchdog) | `OfficeDispatcher` (thread marshal + gate + watchdog) | the §4 heart |
| `TokenManager` | same | `~/.config/com.lo.mcpserver/.token` |
| `/admin` tool toggle | port | same static filter |
| `GuiLog` (Cameo log) | `OfficeLog` (LO file log + GUI log) | see R6 |
| Groovy uses Cameo Open API | Groovy uses UNO API via shared `lib/uno_lib.groovy` | replaces `uno_bridge.py` |

### JSON dependency

LO's JRE ships **no Jackson** (unlike Cameo). The MCP core needs JSON in/out.
Recommendation (D2): **shade `jackson-databind` into the jar** under a private
package (robust argument parsing, matches cameo's proven use of Jackson semantics),
OR hand-roll a minimal reader/writer (zero deps, more care). Lean **shade** for
correctness; it does not collide because LO's JRE has no Jackson to collide with.

### Groovy dependency

LO's JRE ships **no Groovy**. The jar must bundle the Groovy 4.x runtime (fat jar
≈ 8–10 MB). Target **Java 17** for max LO-JRE compatibility (LO on Linux uses the
system JDK 17/21; Windows LO bundles 17+).

---

## 6. MCP tool surface (parity with mcp-libre, in Groovy)

`scripts/` families and the consolidated tools each Groovy file exposes
(`@McpTool` methods, `action=` routing as in mcp-libre):

```tree
scripts/
  core/      server_status, admin_get/set_enabled_tools, admin_reload_scripts
  document/  document(create|info|list|content|status)  save(save|export)
  writer/    structure  cursor  selection  text  search  track_changes  comments
  calc/      spreadsheet(list_sheets|get/set_cell|get/set_range|format|merge|rename|duplicate|delete)
  dev/       python/groovy dev-only checkers — never deployed/loaded (cameo convention)
```

Parity checklist vs mcp-libre's 10 groups: document, structure, cursor, selection,
search, track_changes, comments, save, text, spreadsheet — all covered above. The
**Track-Changes-aware** search/`visible_content` semantics (mcp-libre's headline)
are ported into `writer/search.groovy` + `writer/track_changes.groovy`.

Shared UNO helper (`scripts/lib/uno_lib.groovy`) replaces the 2.8k-line
`uno_bridge.py`: document resolution, cursor/range builders, style helpers,
revision/track-changes traversal. Loaded once by the scanner and injected into each
script's binding (no per-tool duplication).

---

## 7. Risk register

Ranked by (severity × likelihood). "Verified" = read from source/docs this session;
"spike" = must prove in M0 before committing.

| # | Risk | Sev | Likel. | Evidence / why it bites | Mitigation |
|---|---|---|---|---|---|
| R1 | **UNO thread-unsafety → LO hang/corruption** | Critical | High | writeragent docs + LO execution model; it is mcp-libre's live defect | All UNO marshalled to office thread via `OfficeDispatcher`; single gate; watchdog+timeout → structured `office-busy`; scripts run on office thread (correct by construction). **Spike M0** proves the marshal primitive. |
| R2 | **No JRE in LibreOffice** → extension silently never loads | High | Med | Verified: LO needs Java enabled; Linux = system JDK, Windows = bundled; absent → Java component is a no-op | Loud startup health check + `unopkg`-time probe + docs; **Topology B** (sidecar) needs only a JVM, not LO's JRE. |
| R3 | **Groovy not in LO JRE** → must ship runtime | Med | High (certain) | Verified LO JRE has no Groovy | Bundle Groovy 4.x in fat jar (≈8–10 MB); Java 17 target; version-pin. |
| R4 | **No Jackson in LO JRE** → JSON parsing | Med | High | Verified | Shade jackson-databind into private package (D2), or hand-roll. |
| R5 | **Headless message loop may not pump AsyncCallback** → marshal never fires, tools hang | High | Med | `AsyncCallback` posts to the VCL queue; headless pump behaviour is version-dependent (spike) | **Spike M0**; CI runs LO under **Xvfb** (real VCL loop) as the guaranteed path; headless-only as stretch. |
| R6 | **Modal dialog / "keep format?" prompt blocks office thread** | Med | High | Any user interaction or filter-export prompt stalls RED | Watchdog timeout returns `office-busy`; suppress prompts via `FilterOptions`/`InteractionHandler` no-op in `save/export`; never rely on UI. |
| R7 | **GroovyClassLoader metaspace leak / stale class identity** on hot reload | Med | Med | cameo reloads per scan | New loader per scan + drop strong refs; a reload-count metaspace soak test in CI (cameo-style). |
| R8 | **Scripts-dir resolution at runtime ≠ repo dir** | Med | High | cameo AGENTS.md: running plugin resolves scripts from the *deployed* jar dir, editing the repo does nothing | `determineDefaultScriptsDir()` from extension install URL; hot-deploy script; loud doc. |
| R9 | **UNO API drift across LO 7.x → 24.x → 26.x** (track-changes, styles, dispatch) | Med | Med | LO APIs not strictly stable | Pin tested LO versions; CI matrix over 2–3; guard the track-changes traversal behind helpers. |
| R10 | **Feature-parity port volume** — 2.8k-line `uno_bridge.py` + 36→10 tools, incl. track-changes-aware search | Med | High | Read from mcp-libre | Port incrementally by family; keep mcp-libre as executable spec; snapshot tests on fixtures (.odt/.ods). |
| R11 | **Single office executor = throughput ceiling** | Low | Med | by design (RED is one thread) | Acceptable for interactive agents; document; reads that need no dispatch could later batch, but never off-RED. |
| R12 | **HTTP-in-office attack surface** (doc-write MCP reachable locally) | Med | Low | any local process could drive documents | Token on by default, `127.0.0.1` bind only, auth-off only via explicit flag (cameo precedent). |
| R13 | **Licensing of bundled deps** | Low | Low | LO=MPL-2.0; Groovy=Apache-2.0; Jackson=Apache-2.0; mcp-libre=MIT | Extension is a separate work; Apache/MIT deps linked in a self-built jar are MPL-compatible. No conflict. |
| R14 | **Build needs an LO install (ODK jars)** | Med | High (now) | Verified: this box has **no** `/usr/lib/libreoffice`; compile-time needs `ridl/jurt/juh/unoil` jars from LO's `program/` | Install LibreOffice (Arch `pacman -S libreoffice-fresh libreoffice-sdk`) before M1; jar referenced `compileOnly` like cameo's `fileTree(cameoHome/lib)`. |

---

## 8. Build, packaging, deploy, test

**Build** — Gradle (already in `/usr/sbin/gradle`) → shaded fat jar (`mcp-libre-core.jar`)
with Groovy + Jackson shaded in; `compileOnly` the ODK jars from the LO install.
`Makefile` mirrors cameo's `assemblePlugin`/`deploy` split.

**Package** — assemble the `.oxt` (a zip):

```tree
META-INF/manifest.xml          # Java UNO component entry + configuration-data (Addons.xcu)
Addons.xcu                     # Tools menu item / status (optional GUI)
share/java/mcp-libre-core.jar  # fat jar (core + Groovy + Jackson)
scripts/**                     # tool surface (family dirs), hot-reloaded at runtime
```

Java component entry: `media-type="application/vnd.sun.star.uno-component;type=Java"`,
implementation/`CodeBase` referencing the jar; service = `com.sun.star.frame.ProtocolHandler`
(for a menu/protocol trigger) plus the component that boots the HttpServer (mirrors
mcp-libre's `registration.py` auto-start, and cameo's plugin start-on-load).

**Deploy** — `install.sh`: `unopkg add --shared build/lo-mcp-server.oxt` (or
`unopkg add` user scope); restart LO. **Hot-deploy scripts only** (no restart) via
`deploy-scripts.sh` copying into the installed extension's `scripts/` dir and waiting
for the 2s poller — same UX as cameo's `deploy-scripts.sh`.

**Test** — `./test/run.sh [all|offline|live]` (M4), mirror cameo's `validation/` + `tests/` discipline:
- **Offline gates** (no LO): `test/com/.../OfflineTest.groovy` (Java core — scanner +
  schema + JSON-RPC over `DirectMarshaller`) and `SurfaceGate.groovy` (the whole Groovy
  surface parses + every family's tools/schema/writes are discovered — cameo's
  "silent drop can't hide" invariant; the `scanner` walker is `Files.walk`-recursive, so
  the family-subdir layout is covered, not a flat glob).
- **Live `pytest` suite** (`test/.venv`, headless, no Xvfb — M0/D3 proved the marshal
  path pumps headless): `lo_harness.py` launches a fresh-profile headless LO that
  auto-boots the deployed `.oxt`, waits on `/health`, gives a stdlib MCP HTTP client
  (Bearer), and tears down cleanly. `test_surface.py` (live parity), `test_mcp.py`
  (init / 401 / tools-list schema / resources), `test_concurrency.py` (8 parallel
  office-thread reads, own sessions), `test_watchdog.py` (blocking tool → bounded
  `office-timeout`, then office-thread recovery — the SessionGuard analogue).
- Per-instance config (port, scripts dir, `lo.mcp.call.timeout.ms`) flows only via
  `JAVA_TOOL_OPTIONS -D` into the in-JVM `BootJob`; the watchdog suite points a separate
  port + `test/fixture-scripts/watchdog/` (a `wd_sleep`/`wd_ping` pair, NOT in the
  production scripts) at a 2s bound.

---

## 9. Milestones

| MS | Deliverable | Exit test | De-risks |
|---|---|---|---|
| **M0 spike** ✅ **DONE** | headless LO install (Arch) + external Java client over `--accept`; `OfficeDispatcher` marshal round-trip: `AsyncCallback.addCallback` → office-thread UNO read **and** write → back, + watchdog + 8-thread concurrency | **GREEN**: read/write marshalled; watchdog `office-timeout` at 1502 ms mid-5s task; `ok=8 err=0`; office alive. See `M0-FINDINGS.md` | R1 R2 R5 R6 R14 (R9 partial) |
| **M-A0 spike** ✅ **DONE** | Topology A boot: `BootJob` (XML `.components` + `RegistrationClassName` + Jobs `OnStartApp`/`XJob`) deployed via `unopkg add --shared`, boots resident HttpServer in-process headless | **GREEN**: `OnStartApp` auto-fired `CTOR→execute→HttpServer:18765`; `/ping` UNO-read on office thread; **8/8** parallel, office alive. See `A-COMPONENT-BUILD.md §0` | R15 R16 R2 |
| **M1** Java core ✅ **DONE** | hand-written core ported from cameo: `McpTransport` (HttpServer, /mcp, loopback+Bearer), `McpProtocolHandler` (JSON-RPC subset), `McpSession`(+filter), `GroovyScriptScanner` (family=subdir, 2s reload), `TokenManager`, `dispatch/{Marshaller,OfficeDispatcher,OfficeBusyException,DirectMarshaller}` — BLUE/RED seam = the `Marshaller` wraps every Groovy tool body onto the office thread | **GREEN**: offline `OfflineTest.groovy` **13/13**; live in-process `:18765` via curl — initialize+401, tools/list, echo, write-tier, resources, **6/6 parallel** office-thread. Fat jar+.oxt via `build.sh` (vendored Groovy5/Jackson, no network). New gotcha: single `(XComponentContext)` ctor required (loader picks ctor non-deterministically) | R3 R4 R7 R12 |
| **M2** Groovy surface ✅ **DONE** | `lib/uno_lib.groovy` + `uno_dyn.groovy` (Dyn proxy) + families: `document`, `writer` (text/cursor/selection/search/track_changes/comments/structure/style), `calc`; track-changes-aware search | **GREEN**: live suite **30/30** headless (writer round-trip, tracked delete, **visible_content excludes deletions**, accept_all, comments, calc read/write/range/list, PDF export on disk) — now the `test/test_surface.py` pytest module run by `./test/run.sh`; offline `SurfaceGate` **113/0**. Headline fix: visible_content computed from the **`Redline` marker-portion + `RedlineType`="Delete"** signal (the pyuno redline-range/`compareRegion` approach is bridge-broken — see `M0-FINDINGS` landmines). Two bridge landmines closed: (1) `Dyn.resolveMethod` JNI `queryInterface` probe **throws** `IEnvironment` for non-applicable candidates → guard+continue (was failing `sheet.getName()`); (2) BigDecimal→Double in `un()`. | R10 R11 |
| **M3** Packaging ✅ **DONE** | `.oxt` (already assembled at M-A0) + new: `/admin` HTML status page (`McpTransport.sendAdminPage`), `StatusHandler.java` protocol handler (`XDispatchProvider`/`XDispatch`) + `Addons.xcu` (Tools→"MCP Server›Show Server Status") + `ProtocolHandler.xcu` (HandlerSet→`McpStatus`), `install.sh` (shared `unopkg add` + token/port hints; zombie-tolerant live-soffice guard) + `deploy-scripts.sh` (scripts-only hot copy into the shared cache, newest-dir glob) | **GREEN**: `install.sh`→`unopkg add --shared` registers all 4 config pkgs; `/admin` serves 200 (endpoint/tools=50/resources/sessions/uptime/scripts-dir); hot-edit echo.groovy desc + `deploy-scripts.sh` → live `tools/list` reflects it in ~2s **without restart** (revert too), tool count stable 50; menu item present in office config (`Addons/AddonUI/OfficeMenuBar` = `com.haarer.lo.mcpserver.menu`) + protocol mapping present (`ProtocolHandler/HandlerSet` has `com.haarer.lomcp.McpStatus`); `--accept` UNO client instantiates `McpStatus`, `queryDispatch` accepts its `service:` URL / rejects foreign, `dispatch` logs `opened /admin via SystemShellExecute`. Landmine closed: one jar/one `RegistrationClassName` → its `__getServiceFactory` is called for **every** impl in the jar, so it must **delegate by name** (else "does not provide a constructor or factory"); see memory. | R8 |
| **M4** Validation ✅ **DONE (1 version)** | `test/run.sh` (offline → live) + `test/lo_harness.py` (fresh-profile LO launcher, MCP HTTP client, clean teardown) + pytest suite: `test_surface.py` (live parity), `test_mcp.py` (init/401/tools-list schema/resources), `test_concurrency.py` (8 parallel office-thread reads), `test_watchdog.py` (blocking tool → bounded `office-timeout` + recovery); per-instance config via `JAVA_TOOL_OPTIONS -D` (only knob reaching in-JVM BootJob) + `test/fixture-scripts/watchdog/` | **GREEN** (Arch LO 26.8, headless, no Xvfb): `./test/run.sh all` → build ok, `OfflineTest` **13/0**, `SurfaceGate` **113/0**, live pytest **20/20**; re-run green; **0 leftover soffice** after (clean teardown). **NOT met: "CI green over 2 LO versions"** — only this one version tested (no matrix provisioned); R9 drift stays OPEN. Xvfb confirmed unnecessary for the marshal path (M0/D3). | R5 R7 R1 (R9 open) |
| **M5** Docs ✅ **DONE** | `README.md` (what/why, build/install/use, 50-tool surface table, config table via `JAVA_TOOL_OPTIONS`, layout, troubleshooting, arch-in-one-paragraph), `AGENTS.md` (env, build/test cmds, the marshaller-seam invariant, tool-authoring rules, the full bridge-landmine list, "code is truth over docs"), `MIGRATION-from-mcp-libre.md` (transport stdio→HTTP+token, the full 10-action→50-tool mapping table, removed server-control tools, semantic notes) | **GREEN**: README tool table cross-checked against the authoritative offline scan — **50/50 exact** (no missing/extra/typo); MIGRATION lo-mcp tool names all resolve (no phantoms); no placeholders/emoji; menu path corrected to the real top-level menu-bar entry (`OfficeMenuBar` → app menu, not under Tools) in all 3 docs | R16 |

---

## 10. Decisions (accepted 2026-12-15; D1 revised by M0)

- **D1 Topology — CONFIRMED: A (in-process Java UNO component); M-A0 is GREEN.** The
  earlier "A is blocked" reading was **wrong**: `componentmaker`/`regmerge`/`idlc` are
  **legacy, removed upstream on every distro** (not an Arch gap) and **not needed** — a
  Java component registers via a hand-written XML `lo-mcp.components`
  (`loader="com.sun.star.loader.Java2"`) + jar `RegistrationClassName:` (REQUIRED), and
  boots via the **Jobs framework (`OnStartApp` + `XJob.execute(NamedValue[])`)**, a
  pattern LO itself ships. **M-A0 proved it**: `unopkg add --shared` → headless launch
  → `OnStartApp` auto-booted a resident HttpServer in-process; `/ping` marshalled a UNO
  read onto the office thread; 8/8 parallel, office alive. A is primary (more LO-native).
  **B stays the proven fallback.** See `A-COMPONENT-BUILD.md` (§0 = M-A0 results) +
  `M0-FINDINGS.md` (correction).
- **D2 JSON — ACCEPT: shade `jackson-databind`.** (Spike used JDK `com.sun.net.httpserver`
  which is dependency-free; the HTTP core can use it too — final call at M1.)
- **D3 CI/runtime — REVISED: headless `--accept` + port-readiness, Xvfb not required.**
  M0 proved the marshal path works in `--headless`; Xvfb only needed if a UI/dispatch op
  (export modal) needs a real window.
- **D4 Port scope at v1 — ACCEPT: Writer parity + Calc read first**, Calc write in M2 tail.
- **D5 Name/port — ACCEPT: `lo-mcp-server`, port `18765`, `~/.config/com.lo.mcpserver/`.**

---

## 11. Why this is worth doing (and when it isn't)

Worth it: cameo's shape (tiny stable Java protocol core + Groovy hot-reloadable
surface) is a genuinely better fit than a 1.4k-line Python HTTP shim — it removes the
MCP-SDK/FastMCP bridge hop, makes the tool surface editable without restart, and,
once `OfficeDispatcher` lands, **structurally eliminates the class of hang/corruption
bugs** mcp-libre suffers. Not worth it if the target machines can't guarantee a JRE
or an Xvfb/VCL loop — there Topology B (sidecar) or even staying close to mcp-libre's
in-LO approach may be the pragmatic call. M0 exists to make that call on evidence.
