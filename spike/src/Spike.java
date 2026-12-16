package com.haarer.spike;

import com.sun.star.uno.XComponentContext;
import com.sun.star.uno.UnoRuntime;
import com.sun.star.lang.XMultiComponentFactory;
import com.sun.star.lang.XServiceInfo;
import com.sun.star.lang.EventObject;
import com.sun.star.lib.uno.helper.WeakBase;
import com.sun.star.awt.XCallback;
import com.sun.star.awt.XRequestCallback;
import com.sun.star.frame.XDesktop;
import com.sun.star.frame.XComponentLoader;
import com.sun.star.beans.PropertyValue;
import com.sun.star.text.XTextDocument;
import com.sun.star.script.provider.XScriptContext;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * M0 spike (throwaway). Proves, inside a running LibreOffice:
 *   R1/R5: an HTTP worker thread can MARSHAL a UNO call onto the office/UI
 *          thread and get the result back, via com.sun.star.awt.AsyncCallback.
 *   R6   : a slow office-thread op returns office-timeout (watchdog) instead
 *          of hanging the caller.
 *
 * Entry: LO invokes start(XScriptContext) as a Java macro ON the office thread.
 */
public class Spike {

    static final AtomicInteger SEQ = new AtomicInteger();
    static final java.util.List<String> LOG = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    static void log(String m) {
        String s = "[" + Thread.currentThread().getName() + "] " + m; LOG.add(s);
        System.err.println("SPIKE " + s);
        try { java.nio.file.Files.write(java.nio.file.Paths.get("/tmp/lo-m0/spike.log"),
            (s + "\n").getBytes(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); }
        catch (Throwable ig) {}
    }

    // ---- OfficeDispatcher: the heart of the design ----
    static class Item { final Callable<Object> task; final CompletableFuture<Object> f;
        Item(Callable<Object> t){task=t;f=new CompletableFuture<>();} }

    static class Dispatcher extends WeakBase implements XCallback {
        final XComponentContext ctx;
        final XRequestCallback async;
        final ArrayBlockingQueue<Item> queue = new ArrayBlockingQueue<>(64);
        final AtomicBoolean armed = new AtomicBoolean(false);

        Dispatcher(XComponentContext ctx) throws Exception {
            this.ctx = ctx;
            XMultiComponentFactory mcf = ctx.getServiceManager();
            Object cb = mcf.createInstanceWithContext("com.sun.star.awt.AsyncCallback", ctx);
            this.async = (XRequestCallback) UnoRuntime.queryInterface(XRequestCallback.class, cb);
            log("Dispatcher built, AsyncCallback=" + (async != null));
        }

        @SuppressWarnings("unchecked")
        <T> T submit(Callable<Object> task, long timeoutMs) throws Exception {
            Item it = new Item(task);
            queue.add(it);
            if (armed.compareAndSet(false, true)) {
                async.addCallback(this, new Object()); // request a callback on the office thread
            }
            try { return (T) it.f.get(timeoutMs, TimeUnit.MILLISECONDS); }
            catch (TimeoutException te) { throw new TimeoutException("office-timeout after " + timeoutMs + "ms"); }
        }

        // runs ON the office/UI thread (VCL pump), triggered by addCallback()
        @Override public void notify(Object data) {
            Item it = queue.poll();
            if (it != null) {
                try { it.f.complete(it.task.call()); }
                catch (Throwable t) { it.f.completeExceptionally(t); }
            }
            if (!queue.isEmpty() && armed.compareAndSet(false, true)) async.addCallback(this, new Object());
            else armed.set(false);
        }
    }

    static Dispatcher DISP;
    static XTextDocument DOC;
    static HttpServer HTTP;

    // minimal dispatch-path probe: proves LO invokes our Java on any thread
    public void boot(XScriptContext sc) {
        try {
            java.nio.file.Files.write(java.nio.file.Paths.get("/tmp/lo-m0/boot.marker"),
                ("boot called by thread=" + Thread.currentThread().getName()
                    + " ctx=" + (sc != null) + " at " + System.currentTimeMillis() + "\n").getBytes());
        } catch (Throwable t) {
            try { java.nio.file.Files.writeString(java.nio.file.Paths.get("/tmp/lo-m0/boot.err"), String.valueOf(t)); } catch (Exception ig) {}
        }
    }

    // macro entry — called on the office thread
    public void start(XScriptContext sc) {
        try {
            java.nio.file.Files.write(java.nio.file.Paths.get("/tmp/lo-m0/start.marker"),
                ("start called by thread=" + Thread.currentThread().getName() + "\n").getBytes());
            XComponentContext ctx = sc.getComponentContext();
            log("start() on office thread; context=" + (ctx != null));

            DISP = new Dispatcher(ctx);

            // open a hidden writer doc to keep the office process + VCL loop alive
            XDesktop desktop = (XDesktop) UnoRuntime.queryInterface(XDesktop.class,
                    ctx.getServiceManager().createInstanceWithContext("com.sun.star.frame.Desktop", ctx));
            PropertyValue hidden = new PropertyValue(); hidden.Name = "Hidden"; hidden.Value = Boolean.TRUE;
            DOC = (XTextDocument) UnoRuntime.queryInterface(XTextDocument.class,
                    ((XComponentLoader) UnoRuntime.queryInterface(XComponentLoader.class, desktop))
                            .loadComponentFromURL("private:factory/swriter", "_blank", 0, new PropertyValue[]{hidden}));
            log("hidden doc opened: " + DOC.getURL());

            int port = Integer.getInteger("spike.port", 18799);
            HTTP = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            HTTP.createContext("/health", ex -> respond(ex, 200, "{\"status\":\"ok\",\"seq\":" + SEQ.get() + "}"));
            HTTP.createContext("/ping", Spike::handlePing);
            HTTP.createContext("/slow", Spike::handleSlow);
            HTTP.createContext("/log",  ex -> respond(ex, 200, String.join("\n", LOG)));
            HTTP.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4)); // BLUE threads
            HTTP.start();
            log("HTTP started on 127.0.0.1:" + port);
        } catch (Throwable t) {
            log("start FAILED: " + t);
            java.io.StringWriter sw = new java.io.StringWriter(); t.printStackTrace(new java.io.PrintWriter(sw));
            LOG.add(sw.toString());
        }
    }

    static void handlePing(HttpExchange ex) throws java.io.IOException {
        long t0 = System.nanoTime();
        try {
            // BLUE thread marshals a real UNO read to the office thread
            String result = DISP.submit(() -> {
                String url = DOC.getURL();
                int len = DOC.getText().getString().length();
                return "uno-read-ok url=" + url + " textLen=" + len + " thread=" + Thread.currentThread().getName();
            }, 5000);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            SEQ.incrementAndGet();
            respond(ex, 200, "{\"ok\":true,\"elapsedMs\":" + ms + ",\"result\":\"" + esc(result) + "\"}");
        } catch (TimeoutException te) {
            respond(ex, 504, "{\"ok\":false,\"error\":\"" + esc(te.getMessage()) + "\"}");
        } catch (Throwable t) {
            respond(ex, 500, "{\"ok\":false,\"error\":\"" + esc(String.valueOf(t)) + "\"}");
        }
    }

    static void handleSlow(HttpExchange ex) throws java.io.IOException {
        // R6: office task sleeps long; caller's timeout must fire first.
        try {
            String q = ex.getRequestURI().getQuery();
            long sleepMs = 5000; long callTimeout = 1500;
            if (q != null) for (String kv : q.split("&")) {
                if (kv.startsWith("ms=")) sleepMs = Long.parseLong(kv.substring(3));
                if (kv.startsWith("to=")) callTimeout = Long.parseLong(kv.substring(3));
            }
            final long sMs = sleepMs;
            DISP.submit(() -> { Thread.sleep(sMs); return "finished-after-" + sMs; }, callTimeout);
            respond(ex, 200, "{\"ok\":true,\"note\":\"no watchdog\"}");
        } catch (TimeoutException te) {
            respond(ex, 504, "{\"ok\":false,\"error\":\"" + esc(te.getMessage()) + "\"}");
        } catch (Throwable t) {
            respond(ex, 500, "{\"ok\":false,\"error\":\"" + esc(String.valueOf(t)) + "\"}");
        }
    }

    static void respond(HttpExchange ex, int code, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }
    static String esc(String s){return s==null?"null":s.replace("\\","\\\\").replace("\"","\\\"");}
}
