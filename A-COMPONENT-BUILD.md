# Topology A is buildable — `componentmaker` is a non-issue

Date: 2026-12-15. Reverses the D1 conclusion in `M0-FINDINGS.md` / `PLAN.md §10`.
**M-A0 result (added later, 2026-12-15): GREEN — see §6.** Topology A boots and
serves end-to-end, in-process, headless.

## 0. M-A0 RESULTS — Topology A confirmed

`spike/src-a/BootJob.java` + `spike/ma0/{lo-mcp.components,jobs.xcu,META-INF/manifest.xml}`
deployed via `unopkg add --shared`, launched `soffice --headless`. **OnStartApp fired
with no client and no macro** — soffice stderr:
```
MA0 [Thread-5] CTOR(XComponentContext)
MA0 [Thread-7] execute() start
MA0 [Thread-7] Dispatcher AsyncCallback=JNI_proxy… XRequestCallback
MA0 [Thread-7] doc url=
MA0 [Thread-7] HttpServer up on 127.0.0.1:18765
```
Then, against the **live in-process** server: `/health`→ok, `/ping`→
`{"ok":true,"result":"uno-read-ok textLen=0"}` (HTTP thread → AsyncCallback →
office-thread UNO read → back), repeatable, and **8/8 parallel `/ping` ok, office
alive**. Same dispatcher as B, now proven in-process.

### Two gotchas M-A0 caught (both now in the skill)
1. **`RegistrationClassName:` in the jar MANIFEST is REQUIRED, not optional.**
   Without it the Java2 loader throws
   `com.sun.star.loader.CannotActivateFactoryException: Cannot activate jar …`
   (the `.components` XML still resolves the impl→jar URL, but factory activation
   fails). Add to `MANIFEST.MF`:
   ```
   RegistrationClassName: com.haarer.lomcp.BootJob
   UNO-Type-Path: lo-mcp-core.jar
   ```
   (This is why wiki-publisher/nlpsolver jars have it — see §2.)
2. **`XJob`'s method is `execute(NamedValue[])` returning `Object`**, not `run`. The
   Job must return fast (we start the resident HttpServer and return null).
3. `unopkg` as **root requires `--shared`** (system context, visible to any profile);
   run it with **no live soffice** (concurrent instance → `.tmp_` staging, a confound,
   not fatal). `--shared=false` is invalid (use `--shared` or omit). No default profile
   under root → `--shared` is the working path here.

Short version: **`componentmaker`/`regmerge`/`idlc` are legacy, upstream-removed
tools — they are NOT Arch-specific omissions, and modern Java UNO components don't
need them at all.** My M0 claim that "Arch ships no componentmaker → cannot build
`components.rdb` → A boot blocked" was **incorrect**. A is feasible.

## 1. Your two questions, answered

**Can we download `componentmaker` elsewhere?** Not as a usable modern tool, and
you don't want to. It was part of the old ODK; it has been **removed upstream**
(`componentmaker` → split; `regmerge`/`idlc`/`regcomp` retired in the
passive-registration migration ~2013–2015). What's downloadable today is either the
old source (needs the full LO build tree, pointless) or nothing — the feature is
gone from the product, not just from Arch.

**Why doesn't Arch ship it?** Because it isn't an Arch omission — Arch ships exactly
what upstream LO 26.8 ships: the modern toolset (`javamaker`, `cppumaker`,
`unoidl-write`/`unoidl-read`). The retired registry writers simply aren't in the
SDK anymore on **any** distro. Confirmed: `find /` for `componentmaker|regmerge`
returns nothing on this box, and the shipped `odk/docs/tools.html` no longer lists them.

Authority (LibreOffice core maintainer Stephan Bergmann, dev ML 2015):
> "Originally, binary .rdb files were used both for UNOIDL type descriptions
> ('types.rdb') and for information about components' services/singletons
> ('services.rdb'). The latter have been **replaced with XML files** … when
> introducing passive component registration. Instead of actively registering a
> component via regcomp … you now include a component's XML `<component>` element in
> an XML `.rdb` file."

## 2. The proof, from files already on disk

The `wiki-publisher` Java extension is installed here. Its `components.rdb` is **plain
hand-writable XML**, not binary — zero toolchain required:

```xml
<components xmlns="http://openoffice.org/2010/uno-components">
  <component loader="com.sun.star.loader.Java2" uri="./mediawiki.jar">
    <implementation name="com.sun.star.wiki.WikiEditorImpl">
      <service name="com.sun.star.wiki.WikiEditor"/>
    </implementation>
  </component>
</components>
```

All the runtime pieces exist in `libreoffice.jar` (verified this session):
`com.sun.star.comp.loader.JavaLoader` (the `Java2` loader), `comp.loader.FactoryHelper`,
`lang.XSingleServiceFactory`, `registry.XRegistryKey`, `task.XJob`, `task.JobExecutor`.

## 3. What A actually needs (no `componentmaker`)

### 3a. Registration — XML `.components`, passive
Ship a `lo-mcp.components` (media-type `application/vnd.sun.star.uno-components`)
like the wiki-publisher one, listing the jar (`loader="com.sun.star.loader.Java2"`,
`uri="./lo-mcp-core.jar"`) and each implementation + its service. The implementation
classes extend `WeakBase` and expose the static `__getServiceFactory(...)` hook
(the Java2 loader calls it). The jar `MANIFEST.MF` MUST keep `RegistrationClassName:`
**+** `UNO-Type-Path:` — **M-A0 proved this is required**, not optional: without it the
Java2 loader throws `CannotActivateFactoryException: Cannot activate jar …`.

Only if we ever define **custom UNO IDL types** (we don't — the surface is stock
`com.sun.star.*` + plain services) would we need `unoidl-write` to emit a types.rdb.

### 3b. Boot trigger — Jobs/`OnStartApp` + `XJob` (the real unknown, and it's small)
A Java *component* is instantiated on demand, not at startup, so we need a trigger.
The supported, non-macro, no-IDE mechanism is the **Jobs** framework: a one-shot
service implementing `com.sun.star.task.XJob`, bound to `OnStartApp` by config. LO's
own SDK ships this exact pattern (`sdk/examples/…/JobsAddon/Jobs.xcu`); community
"extension runs on LibreOffice startup" answers use it too.

```xml
<!-- jobs.xcu : media-type application/vnd.sun.star.configuration-data -->
<oor:component-data oor:name="Jobs" oor:package="org.openoffice.Office"
    xmlns:oor="http://openoffice.org/2001/registry" xmlns:xs="http://www.w3.org/2001/XMLSchema">
  <node oor:name="Jobs">
    <node oor:name="LomcpBoot" oor:op="fuse">
      <prop oor:name="Service" oor:type="xs:string"><value>com.haarer.lomcp.LomcpBoot</value></prop>
    </node>
  </node>
  <node oor:name="Events">
    <node oor:name="OnStartApp" oor:op="fuse">            <!-- fuse, not replace -->
      <node oor:name="JobList"><node oor:name="LomcpBoot" oor:op="fuse"/></node>
    </node>
  </node>
</oor:component-data>
```

`BootJob extends WeakBase implements XJob` — its `execute(NamedValue[])` (the XJob
method; **not `run`**) starts the `HttpServer` + `OfficeDispatcher` and **returns null
fast** (Jobs must not block the app thread), so the server stays resident after the Job
returns. The Job is instantiated by the JobExecutor as a service; the
`__getServiceFactory` + `RegistrationClassName:` pattern from §3a applies. It runs on an
app/worker thread, so the dispatcher marshals UNO onto the office thread via
`AsyncCallback` (M0's machinery, proven here in-process).

### 3c. `.oxt` layout (no build tool beyond javac + zip)
```
META-INF/manifest.xml        # entries: lo-mcp.components(unocomponents), jobs.xcu(config-data),
                             #          lo-mcp-core.jar(plain file-entry)
lo-mcp.components            # §3a
jobs.xcu                     # §3b
lo-mcp-core.jar              # javac -cp libreoffice.jar; MANIFEST: RegistrationClassName
scripts/**/*.groovy          # hot-reloaded surface (resolved from the jar's install dir)
```
Build: `javac --release 17 -cp /usr/lib/libreoffice/program/classes/libreoffice.jar`,
`jar`, hand-write the two XML files, `zip` → `.oxt`. Install: `unopkg add`. Restart LO.
Same fat-jar-Groovy decision as before (D2/D3 unchanged).

## 4. Residual unknown → small spike, not a blocker

The one thing I have **not** yet executed end-to-end is the **Jobs/`OnStartApp` →
`XJob` → resident HttpServer** boot, headless, on this LO 26.8. Everything it depends
on is present and matches shipped examples, but "present + matches docs" ≠ "ran here".
This is now **M-A0**, the only remaining risk gate, and it is bounded: one Java class +
two XML files + `unopkg add` + observe the port bind. If it fires (very likely, it's a
standard pattern), **A becomes the primary topology** as you prefer.

Updated risk register delta:
| Risk | Was | Now |
|---|---|---|
| ~~R15 A-boot: no `componentmaker` for rdb~~ | (false blocker) | **CLOSED** — rdb is XML; tools obsolete upstream |
| ~~R16 A-boot: Jobs/`OnStartApp` XJob resident-startup headless~~ | new, Medium | **CLOSED — M-A0 GREEN** (§0): boots + serves + 8/8 concurrency, headless |

## 5. Why you're right that A is "more native"

A runs inside LO's process, uses LO's own JRE/loader, registers a real UNO service,
boots via LO's Jobs framework, and touches UNO with no socket hop — the same model
`cameo-saf-mcp-server` uses in Cameo. B trades that for "one JVM we control + a socket",
which was only ever chosen because I believed A couldn't boot here. That premise is
retracted, and **M-A0 (see §0) proved A boots and serves end-to-end, headless**, so
**A is the chosen primary topology**. B stays as the proven fallback (and is still the
quicker path for CI that must not depend on `.oxt` install).
