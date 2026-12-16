# M0 Spike Findings — Office-thread marshal primitive

Date: 2026-12-15. Scope: prove/de-risk R1, R2, R5, R6 from `PLAN.md` before any
real implementation. Throwaway code lives in `spike/` (kept for reproduction).

## Verdict

**GO.** The load-bearing risk — marshalling UNO work from a background (HTTP/MCP)
thread onto LibreOffice's single office/UI thread and back, with a watchdog that
prevents hangs — is **proven working in headless LibreOffice 26.8.3.1**. The chosen
marshal primitive is **`com.sun.star.awt.AsyncCallback`** (`XRequestCallback.addCallback`
→ `XCallback.notify(Object)`, delivered on the office thread).

## What was proven (external client over the UNO socket bridge)

`soffice --headless --accept='socket,host=127.0.0.1,port=2002;urp;…'` + an external
Java client (`spike/src/RemoteSpike.java`) that registers itself as an `XCallback`
proxy and drives `AsyncCallback`. Clean run output:

```
PING_RESULT uno-read-ok url= textLen=0                  ← UNO read marshalled to office thread, returned
WRITE_RESULT now textLen=24                             ← UNO write executed on office thread
SLOW_RESULT office-timeout after 1500ms elapsedMs=1502  ← watchdog freed caller mid-5s office task (no hang)
CONCURRENT_RESULT ok=8 err=0 (all serialised)           ← 8 blue threads → office thread, no crash
ALIVE_RESULT office-alive textLen=24                    ← office thread healthy after wedged op + hammer
DONE
```

Mapped to the risk register:

| Risk | Result | Evidence |
|---|---|---|
| **R1** UNO thread-unsafety | **mitigated by design** — every UNO call runs inside `notify()` on the office thread | PING/WRITE results; office never corrupted |
| **R5** headless may not pump `AsyncCallback` | **PASS — headless pumps it** | callback fired & returned in `--headless` |
| **R6** modal/slow op wedges office thread | **PASS — bounded** | watchdog returned `office-timeout` at 1502 ms while the office task slept 5 s; caller freed, office survived |
| **R2** JRE present | **PASS** | LO loaded `ScriptProviderForJava` + our `libreoffice.jar` client |

### Dispatcher correctness (one real bug found and fixed)

The office thread is **single and serialized**: a task that blocks the office thread
(a 5 s sleep) also stalls every queued task behind it. The watchdog frees the
*caller* (structured `office-timeout`), not the office thread — which is exactly the
`SessionGuard` semantics we want. The first run showed `ok=0 err=8` purely from a
**re-arm bug**: `armed` was left set after the abandoned slow task, so no new
`addCallback` fired and the 8 hammer ops starved. Fix: clear `armed` at callback
entry, run the task, re-arm after (`spike/src/RemoteSpike.java:73-82`). Re-run → `ok=8 err=0`.

This is a **production design rule**: the dispatcher must re-arm reliably even when a
task's future times out and the task later completes; and a wedged office task is a
real availability hazard → keep the watchdog bound short and surface `office-busy`.

## What was NOT resolved — in-process auto-start trigger (Topology A boot)

The external-bridge path works perfectly, but **getting Java to auto-start inside
`soffice` on launch did not**, in this environment, by any macro route tried:

- Command-line Java macro URL (`vnd.sun.star.script:…Spike.start?language=Java`) —
  never invoked (even the shipped `HelloWorld`/`Highlight` macros printed nothing).
- `macro:///Standard.Module1.Go` Basic dispatch — **opened the Basic IDE window**
  (`"My Macros & Dialogs.Standard — LibreOffice Basic"`) instead of running headless;
  macro trust/IDE behavior under Xvfb made it a rabbit hole, and Basic edits
  sometimes didn't reload.

This does **not** affect the marshal proof (the real M0 gate). The macro routes were the
**wrong trigger for A**, not the only one — the supported trigger is the **Jobs framework
(`OnStartApp` + `XJob`)**, and registration is a **hand-written XML `lo-mcp.components`**
file (`loader="com.sun.star.loader.Java2"`).

> **CORRECTION (later same day):** the line below claiming A needs `componentmaker` was
> **wrong**. `componentmaker`/`regmerge`/`idlc` are legacy tools removed upstream on
> **every** distro (not an Arch gap) and **not needed**: a Java component registers with a
> plain-XML `.components` file (cf. the shipped `wiki-publisher`) and boots via Jobs/
> `OnStartApp`. **A is buildable and is the chosen primary topology**, gated by a small
> `M-A0` boot spike. Full analysis: `A-COMPONENT-BUILD.md`. B stays the proven fallback.

## Hard-won environment facts (record so M1+ doesn't rediscover them)

Build / classpath (Arch `libreoffice-fresh` 26.8.3.1 + `libreoffice-sdk`):
- `program/classes/{ridl,unoil,jurt,juh}.jar` are **382-byte stubs**; the real
  API is in **`program/classes/libreoffice.jar`** (~2.2 MB), referenced via the stubs'
  `Class-Path`. Compile against `libreoffice.jar` only.
- `UnoRuntime` is **`com.sun.star.uno.UnoRuntime`** (NOT `com.sun.star.bridge`).
- `WeakBase` is **`com.sun.star.lib.uno.helper.WeakBase`**.
- **`XCallback` method is `notify(Object)`** (modern IDL), not `callback(EventObject,Any)`.
- `XText` has **no `createEnumeration()`**; to get a collapsed insert range use
  `doc.getText().getStart()` (XText extends XSimpleText extends XTextRange).
- **A remote UNO callback object must `extends WeakBase`** or the bridge rejects it
  (`IllegalArgumentException: Object instance does not represent UNO value`); and
  `addCallback(this, new Object())` fails for the same reason — **pass `null`** for the `any`.
- Arch SDK has no `componentmaker`/`regmerge`/`idlc` — **but they are obsolete upstream,
  not needed**: a Java component registers via a plain-XML `lo-mcp.components` file
  (`application/vnd.sun.star.uno-components`). The modern writer if ever needed is
  `unoidl-write` (shipped). **A-boot is NOT blocked by this** — see `A-COMPONENT-BUILD.md`.

Operational landmines for CI (cost many cycles):
- **`pkill -9 soffice` leaves a stale `UserInstallation/.lock`** → the next launch
  pops a recovery/lock modal → **hangs with no output**. Use graceful `TERM`, or
  delete `<profile>/.lock` before relaunching.
- **First-run profile generation is slow (30–60 s)** and `--terminate_after_init`
  returns *before* it finishes → incomplete profile → dialog. Pre-generate a seed
  profile once and copy it, and give readiness probes **≥ 90 s**.
- Reliable headless server pattern that worked: launch under a supervised service
  with a **port-readiness probe** (`--accept` + wait for the TCP port), then drive an
  external client. (Reproduced via the `lo-accept` service on port 2002.)

## Updated decisions

- **D2 JSON** — unchanged: shade `jackson-databind` (still needed by the HTTP core;
  this spike used the JDK `com.sun.net.httpserver`, which is also fine and dependency-free).
- **D3 CI** — **update**: run headless `--accept` with a pre-generated profile + port
  readiness; Xvfb is **not required** for the marshal path (proven headless). Keep
  Xvfb only if a UI/dispatch op (export dialogs) needs a real window.
- **D1 Topology — CONFIRMED: A; M-A0 GREEN.** The "A's auto-start unresolved" reading was
  a **misread**: the macro routes were the wrong trigger; the supported one is
  Jobs/`OnStartApp`+`XJob.execute(NamedValue[])` + a hand-written XML `.components` file +
  jar `RegistrationClassName:` (required). **M-A0 proved A boots and serves end-to-end
  headless** (auto `OnStartApp` → resident HttpServer; `/ping` office-thread UNO read;
  8/8 parallel). A is primary; **B stays the proven fallback**. M0 still stands for proving
  the marshal+watchdog primitive is **topology-independent** and works headless. See
  `A-COMPONENT-BUILD.md` (§0) .

## Reproduction

```
# terminal 1: headless accept server (use a fresh UserInstallation)
soffice --headless --norestore --nofirststartwizard \
  -env:UserInstallation=file:///tmp/srvB \
  --accept='socket,host=127.0.0.1,port=2002;urp;StarOffice.ServiceManager'
# wait for 127.0.0.1:2002 to listen (allow up to ~90s first run)
# terminal 2: client
javac --release 17 -cp /usr/lib/libreoffice/program/classes/libreoffice.jar -d classes src/RemoteSpike.java
java  -cp classes:/usr/lib/libreoffice/program/classes/libreoffice.jar com.haarer.spike.RemoteSpike
```
`spike/src/Spike.java` is the in-process macro variant (dispatcher identical); left in
place as the seed for Topology A once its boot is solved.
