# Agent context

Working notes for agents developing lo-mcp-server. Read `README.md` and
`PLAN.md` first for what the project is and the decision log. `M0-FINDINGS.md`
and `A-COMPONENT-BUILD.md` record the spike evidence behind the architecture.

## Environment

- Build/test host: Arch Linux, **LibreOffice `libreoffice-fresh` (26.8)**, system
  JDK (Java 27 runs; `build.sh` compiles `--release 17`). All validation runs
  **headless** (no Xvfb — the AsyncCallback marshal path pumps in `--headless`).
- LibreOffice's real UNO API is in
  `/usr/lib/libreoffice/program/classes/libreoffice.jar`; the `ridl/jurt/juh/unoil`
  jars beside it are 382-byte stubs — do **not** put them on the classpath.
- `unopkg`/`soffice` are on `PATH`. Running as root, `unopkg add` **requires
  `--shared`** (system context) and **must not run while a live `soffice.bin` is
  up** (it stages a bad copy; zombies from `pkill -9` are harmless — ignore
  `STAT` `Z*`).

## Agent behavior

- **Never commit, push, or perform any git-modifying operation** unless the user
  explicitly asks. This repo may not even be a git checkout.
- Do not add emojis to files.
- Read `README.md`/`PLAN.md` at session start; do not rewrite them unless asked.
- When in doubt about a destructive operation, ask first.
- Prefer boring, evidence-backed changes: the bridge has sharp edges (below).
  Do not re-derive them from memory — consult the `libreoffice-uno-java-bridge`
  skill and `M0-FINDINGS.md`.

## Build / test commands

- `./build.sh` — fat jar + `.oxt` (javac/jar/zip, vendored Groovy+Jackson, no
  network). Output: `build/libs/lo-mcp-core.jar`, `build/libs/lo-mcp-server-0.1.0.oxt`.
- `./install.sh [--no-build]` — deploy the `.oxt` shared. Needs no live soffice.
- `./deploy-scripts.sh` — copy `scripts/**` into the installed extension's
  scripts dir; the running server hot-reloads in ~2s (no restart, sessions
  survive). For fast iteration on the tool surface while LO is running.
- `./test/run.sh [all|offline|live]` — offline gates then the live pytest suite.
  The live suite launches its own fresh-profile headless instances and tears them
  down; run no other soffice concurrently if you want deterministic results.
- Offline gate alone (quick): run `SurfaceGate.groovy` / `OfflineTest.groovy` with
  `groovy.ui.GroovyMain` over `build/classes:vendor/*:libreoffice.jar` (see
  `test/run.sh` for the exact classpath). Both exit 0 pass / 1 fail.

## The one structural invariant: the marshaller seam

Blue threads (transport, protocol, scanner, session) run on HTTP worker threads
and **NEVER touch UNO**. Anything UNO must go through the `Marshaller`
(`src/com/haarer/lomcp/dispatch/`) to be executed on LibreOffice's single
office/UI thread. Production is `OfficeDispatcher` (`AsyncCallback`); offline
unit tests inject `DirectMarshaller` (runs on the calling thread) so the whole
JSON/Groovy pipeline is testable without LibreOffice. Every Groovy tool body is
wrapped by the scanner onto the office thread — do not call UNO in a protocol or
transport class, and do not add a UNO touch that bypasses the seam.

## Adding / changing tools (the Groovy surface)

- A tool is a Groovy script under `scripts/<family>/*.groovy`; **the
  subdirectory is the family** (the scanner derives it from the path). Shared
  helpers live in `scripts/lib/` (`UnoLib`, `UnoDyn`) — the scanner loads `lib/`
  first so family scripts can reference them.
- Annotate the method with `@McpTool(name=…, description=…)` and each argument
  with `@McpToolArgument(name=…, type=…, description=…, required=…)`. Set
  `write = true` for anything that mutates the document (it participates in the
  write-busy backpressure).
- Scripts run **on the office thread** (marshalled), and reach LibreOffice via
  `com.lo.scripts.lib.UnoLib` (doc resolution, cursors/ranges, track-changes) —
  NOT via injected globals. UNO objects are wrapped by the `Dyn` dynamic proxy
  (`uno_dyn.groovy`), which resolves methods against the proxy's declared
  interfaces.
- After editing, verify offline: the surface gate asserts per-family tool counts
  and a representative schema — **add the new tool to `SurfaceGate`'s `EXPECT`
  map** so a silent drop can't hide. Then `./test/run.sh offline`.
- Groovy number literals are `BigDecimal`; the JNI bridge cannot marshal them to
  `any`/typed `double` props. `UnoDyn.un()` normalises to `Double` — do not hand
  a raw BigDecimal to a UNO setter.

## Bridge landmines (all paid for; see the skill + M0-FINDINGS)

- The callback object **must `extend com.sun.star.lib.uno.helper.WeakBase`** and
  `addCallback(this, null)` (a `new Object()` or a plain object throws
  "Object instance does not represent UNO value"). `XCallback`'s method is
  `notify(Object)`.
- Jar manifest MUST have `RegistrationClassName` + `UNO-Type-Path`, else the
  Java2 loader throws "Cannot activate jar".
- **One `RegistrationClassName` per jar + multiple `<implementation>`**: that
  class's `__getServiceFactory` is called for EVERY impl; delegate by name to the
  others, else `createInstanceWithContext` throws "does not provide a constructor
  or factory".
- Startup is Jobs `OnStartApp` (`jobs.xcu` → `XJob.execute(NamedValue[])`), NOT a
  macro. `execute` must return fast (start the server, don't block the app thread).
- Per-instance config reaches the in-JVM boot job only via `JAVA_TOOL_OPTIONS -D`.
- `unopkg add --shared` prints nothing when already installed — verify with
  `unopkg list --shared`.
- `pkill -9 soffice` leaves a stale `UserInstallation/.lock` that hangs the next
  launch on a recovery modal; the test harness kills per-profile
  (`pkill -f UserInstallation=file://<profile>`) and clears the lock.
- Track changes over the Java bridge: redline objects are NOT usable as
  `XTextRange` for `compareRegion*` (throws natively). The bridge-safe signal is
  the empty `TextPortionType=="Redline"` marker portion carrying
  `RedlineType`="Delete"/"Insert" — implemented in `UnoLib.filterTrackedDeletions`
  / `deletionSpans`. The pyuno (mcp-libre) approach does not translate.

## Docs / scope

- `README.md`, `AGENTS.md` (this file), `MIGRATION-from-mcp-libre.md` are the
  user docs; keep them in sync with the tool surface and commands. `PLAN.md` is
  the decision log — append decisions, don't rewrite history.
- Single-context repo. The authoritative tool surface is the offline scan
  (`SurfaceGate`'s `EXPECT` map and `./test/run.sh offline`), not prose — when
  they disagree, the code is truth and the docs are the bug.
