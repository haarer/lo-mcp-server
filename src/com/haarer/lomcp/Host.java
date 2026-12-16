package com.haarer.lomcp;

import com.sun.star.lang.XMultiComponentFactory;
import com.sun.star.uno.XComponentContext;

/**
 * Static bridge from Groovy tool scripts to LibreOffice, mirroring the cameo
 * convention where scripts reach the host through a singleton
 * ({@code Application.getInstance()}) rather than an injected binding. The
 * Groovy tool bodies call {@code Host.context()} / {@code Host.service(name)} to
 * reach the UNO service manager and create UNO services.
 *
 * Set once at boot ({@link BootJob#execute}) on the office thread; read from tool
 * bodies, which the {@code OfficeDispatcher} always runs on that same office
 * thread, so every UNO touch through Host is on-thread by construction.
 */
public final class Host {
    private static volatile XComponentContext context;
    private Host() {}

    public static void set(XComponentContext ctx) { context = ctx; }
    public static XComponentContext context() { return context; }
    public static boolean ready() { return context != null; }

    public static XMultiComponentFactory serviceManager() {
        XComponentContext c = context;
        if (c == null) throw new IllegalStateException("Host: no component context (server not booted)");
        return c.getServiceManager();
    }

    /** Create a UNO service by name against the current context. Convenience for
     *  Groovy: {@code Host.service("com.sun.star.frame.Desktop")}. */
    public static Object service(String name) throws Exception {
        return serviceManager().createInstanceWithContext(name, context);
    }
}
