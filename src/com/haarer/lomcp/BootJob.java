package com.haarer.lomcp;

import com.sun.star.beans.NamedValue;
import com.sun.star.lang.XMultiServiceFactory;
import com.sun.star.lang.XServiceInfo;
import com.sun.star.lang.XSingleServiceFactory;
import com.sun.star.registry.XRegistryKey;
import com.sun.star.comp.loader.FactoryHelper;
import com.sun.star.lib.uno.helper.WeakBase;
import com.sun.star.uno.XComponentContext;

import com.sun.star.task.XJob;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The component + startup entry point (Topology A, proven in M-A0).
 *
 * Registered passively via lo-mcp.components (loader Java2) + the jar's
 * RegistrationClassName manifest attribute, and booted by the LibreOffice Jobs
 * framework on OnStartApp. execute() runs on the app thread; it starts the
 * resident McpServer (which marshals UNO onto the office thread itself) and
 * returns fast, so the server stays alive after the Job completes.
 *
 * Config (system properties, overridable at LO start or via a future config UI):
 *   lo.mcp.port        (default 18765)
 *   lo.mcp.host        (default 127.0.0.1; keep loopback)
 *   lo.mcp.scripts     scripts dir; default resolved next to the installed jar
 *   lo.mcp.call.timeout.ms (default 15000)
 *   lo.mcp.server.auth (default true)
 */
public class BootJob extends WeakBase implements XJob, XServiceInfo {

    static final String IMPL = "com.haarer.lomcp.BootJob";
    static final String SVC  = "com.haarer.lomcp.BootJob";

    // The jar has ONE RegistrationClassName (BootJob); the Java2 loader calls this
    // factory for EVERY <implementation> in lo-mcp.components, so it must delegate
    // to the other impls' factories by name (a null return here is what surfaces
    // as "Implementation … does not provide a constructor or factory").
    public static XSingleServiceFactory __getServiceFactory(String implName,
            XMultiServiceFactory mf, XRegistryKey key) {
        if (implName.equals(IMPL)) return FactoryHelper.getServiceFactory(BootJob.class, SVC, mf, key);
        if (implName.equals(StatusHandler.IMPL))
            return StatusHandler.__getServiceFactory(implName, mf, key);
        return null;
    }
    public static boolean __writeRegistryServiceInfo(XRegistryKey key) {
        // aggregate with | (not &&) so one impl writing its info is enough to
        // keep the registration alive regardless of FactoryHelper's return.
        return FactoryHelper.writeRegistryServiceInfo(IMPL, SVC, key)
            | StatusHandler.__writeRegistryServiceInfo(key);
    }

    private final XComponentContext ctx;

    // Single constructor: the Java2/FactoryHelper loader reflects over the
    // declared constructors, so a second (XMultiServiceFactory) ctor is
    // non-deterministically chosen and yields a null context. Exactly one
    // (XComponentContext) ctor is the proven shape (cf. shipped WikiEditorImpl).
    public BootJob(XComponentContext ctx) {
        if (ctx == null) throw new IllegalArgumentException("BootJob: null XComponentContext");
        this.ctx = ctx;
    }

    @Override
    public Object execute(NamedValue[] args) {
        try {
            if (McpRuntime.isRunning()) {
                OfficeLog.info("BootJob: server already running, skipping");
                return null;
            }
            // Publish the component context BEFORE any tool can run: every UNO tool
            // body reaches LibreOffice through the static Host holder (Host.context/
            // service/serviceManager). Without this, Host.context() is null and each
            // UNO call throws "no component context" (echo survives only because it
            // never touches Host).
            Host.set(ctx);
            int port = Integer.getInteger("lo.mcp.port", 18765);
            String host = System.getProperty("lo.mcp.host", "127.0.0.1");
            long timeout = Long.getLong("lo.mcp.call.timeout.ms", 15000L);
            String scripts = resolveScriptsDir();
            OfficeLog.info("BootJob.execute() on " + Thread.currentThread().getName()
                + "; scripts=" + scripts + " port=" + port);
            var server = new McpServer(ctx, scripts, host, port, timeout);
            McpRuntime.set(server);
            OfficeLog.info("lo-mcp-server started on " + host + ":" + port);
        } catch (Throwable t) {
            OfficeLog.error("BootJob failed: " + t);
            t.printStackTrace(System.err);
        }
        return null;
    }

    /** Resolve the deployed scripts dir (R8). Preference:
     *  1. -Dlo.mcp.scripts if it exists
     *  2. <extension dir>/scripts, where the extension dir is inferred from
     *     the location of THIS class's jar (the deployed .oxt layout keeps
     *     lo-mcp-core.jar and scripts/ as siblings).
     *  3. repo fallback (dev): CWD-relative scripts/. */
    private String resolveScriptsDir() {
        String explicit = System.getProperty("lo.mcp.scripts");
        if (explicit != null && Files.isDirectory(Path.of(explicit))) return explicit;

        try {
            var loc = BootJob.class.getProtectionDomain().getCodeSource().getLocation();
            if (loc != null) {
                var jarPath = Path.of(loc.toURI());                 // .../lo-mcp-core.jar
                var sibling = jarPath.resolveSibling("scripts");    // .../scripts
                if (Files.isDirectory(sibling)) return sibling.toString();
            }
        } catch (Exception ignored) {}

        var repo = Path.of("scripts");
        if (Files.isDirectory(repo)) return repo.toAbsolutePath().toString();
        return "scripts";
    }

    @Override public String getImplementationName() { return IMPL; }
    @Override public boolean supportsService(String s) { return SVC.equals(s); }
    @Override public String[] getSupportedServiceNames() { return new String[]{SVC}; }
}
