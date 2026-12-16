package com.haarer.lomcp;

import com.sun.star.beans.PropertyValue;
import com.sun.star.comp.loader.FactoryHelper;
import com.sun.star.frame.DispatchDescriptor;
import com.sun.star.frame.XDispatch;
import com.sun.star.frame.XDispatchProvider;
import com.sun.star.frame.XStatusListener;
import com.sun.star.lang.XMultiServiceFactory;
import com.sun.star.lang.XServiceInfo;
import com.sun.star.lang.XSingleServiceFactory;
import com.sun.star.lib.uno.helper.WeakBase;
import com.sun.star.registry.XRegistryKey;
import com.sun.star.system.SystemShellExecute;
import com.sun.star.system.SystemShellExecuteFlags;
import com.sun.star.system.XSystemShellExecute;
import com.sun.star.uno.XComponentContext;
import com.sun.star.util.URL;

/**
 * Protocol handler behind the extension's Tools-menu "Show Server Status" item.
 *
 * Addons.xcu registers a menu item whose URL is
 *   service:com.haarer.lomcp.McpStatus?show_status
 * ProtocolHandler.xcu maps HandlerSet/com.haarer.lomcp.McpStatus to this
 * service; the frame queries this handler for such URLs (queryDispatch), and
 * dispatch() opens the server's /admin page in the system browser (UNO
 * SystemShellExecute, xdg-open fallback). In a headless instance with no
 * display the open fails harmlessly and is logged.
 *
 * Passive registration follows the BootJob shape (lo-mcp.components +
 * __getServiceFactory); unlike BootJob this is instantiated on demand by the
 * frame's protocol-handler enumeration rather than by Jobs OnStartApp.
 */
public class StatusHandler extends WeakBase implements XDispatchProvider, XDispatch, XServiceInfo {

    public static final String IMPL = "com.haarer.lomcp.StatusHandler";
    public static final String SVC  = "com.haarer.lomcp.McpStatus";
    static final String PREFIX = "service:com.haarer.lomcp.McpStatus";

    private final XComponentContext ctx;

    // Single (XComponentContext) ctor — same proven shape as BootJob.
    public StatusHandler(XComponentContext ctx) {
        if (ctx == null) throw new IllegalArgumentException("StatusHandler: null XComponentContext");
        this.ctx = ctx;
    }

    public static XSingleServiceFactory __getServiceFactory(String implName,
            XMultiServiceFactory mf, XRegistryKey key) {
        if (implName.equals(IMPL)) return FactoryHelper.getServiceFactory(StatusHandler.class, SVC, mf, key);
        return null;
    }
    public static boolean __writeRegistryServiceInfo(XRegistryKey key) {
        return FactoryHelper.writeRegistryServiceInfo(IMPL, SVC, key);
    }

    // ---- XDispatchProvider ------------------------------------------------

    @Override
    public XDispatch queryDispatch(URL aURL, String TargetFrameName, int SearchFlags) {
        String full = (aURL == null) ? null : aURL.Complete;
        return (full != null && full.startsWith(PREFIX)) ? this : null;
    }

    @Override
    public XDispatch[] queryDispatches(DispatchDescriptor[] Requests) {
        XDispatch[] out = new XDispatch[Requests.length];
        for (int i = 0; i < Requests.length; i++) {
            out[i] = queryDispatch(Requests[i].FeatureURL, Requests[i].FrameName, Requests[i].SearchFlags);
        }
        return out;
    }

    // ---- XDispatch ---------------------------------------------------------

    @Override
    public void dispatch(URL aURL, PropertyValue[] Args) {
        String full = (aURL == null) ? "" : aURL.Complete;
        int q = full.indexOf('?');
        String command = (q >= 0) ? full.substring(q + 1) : "";
        if (!command.isEmpty() && !command.startsWith("show_status")) {
            OfficeLog.warn("StatusHandler: unknown command '" + command + "'");
            return;
        }
        openAdminPage();
    }

    @Override public void addStatusListener(XStatusListener l, URL u) {}
    @Override public void removeStatusListener(XStatusListener l, URL u) {}

    private void openAdminPage() {
        var server = McpRuntime.get();
        int port = (server != null) ? server.getPort() : 18765;
        String url = "http://127.0.0.1:" + port + "/admin";

        // System browser via UNO SystemShellExecute (URIS_ONLY), xdg-open fallback.
        try {
            XSystemShellExecute shell = SystemShellExecute.create(ctx);
            shell.execute(url, "", SystemShellExecuteFlags.URIS_ONLY);
            OfficeLog.info("StatusHandler: opened " + url + " via SystemShellExecute");
            return;
        } catch (Exception e) {
            OfficeLog.info("StatusHandler: SystemShellExecute failed (" + e.getMessage() + "), trying xdg-open");
        }
        try {
            new ProcessBuilder("xdg-open", url).redirectErrorStream(true).start();
            OfficeLog.info("StatusHandler: opened " + url + " via xdg-open");
        } catch (Exception e) {
            OfficeLog.warn("StatusHandler: could not open " + url + " (" + e.getMessage() + ")");
        }
    }

    // ---- XServiceInfo -------------------------------------------------------

    @Override public String getImplementationName() { return IMPL; }
    @Override public boolean supportsService(String s) { return SVC.equals(s); }
    @Override public String[] getSupportedServiceNames() { return new String[]{ SVC }; }
}
