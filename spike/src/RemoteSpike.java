package com.haarer.spike;

import com.sun.star.bridge.XUnoUrlResolver;
import com.sun.star.uno.UnoRuntime;
import com.sun.star.uno.XComponentContext;
import com.sun.star.lang.XMultiComponentFactory;
import com.sun.star.lang.XMultiServiceFactory;
import com.sun.star.lang.EventObject;
import com.sun.star.lib.uno.helper.WeakBase;
import com.sun.star.awt.XCallback;
import com.sun.star.awt.XRequestCallback;
import com.sun.star.frame.XDesktop;
import com.sun.star.frame.XComponentLoader;
import com.sun.star.beans.PropertyValue;
import com.sun.star.text.XTextDocument;

import java.io.PrintStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * M0 spike, EXTERNAL-client variant.
 *
 * Drives a live LibreOffice over the UNO socket bridge (--accept). This is the
 * faithful shape of the production problem for BOTH topologies: an off-office
 * thread must get UNO work executed on LO's office/UI thread. The in-LO
 * AsyncCallback proxy is the marshal primitive; addCallback() schedules it on
 * the office thread and the callback is delivered back here (via the bridge)
 * ON that office thread, where the UNO read is performed.
 *
 * Proves:
 *   R1/R5: marshal HTTP-thread task -> office thread -> UNO read -> back.
 *          Headless VCL pump DOES fire AsyncCallback (or it doesn't -> R5).
 *   R6   : slow office task -> caller's watchdog -> office-timeout (no hang).
 *   tool : live-doc read over UNO (tool-surface feasibility).
 */
public class RemoteSpike extends WeakBase implements XCallback {

    static final java.util.List<String> LOG = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    static void log(String m){ String s="["+Thread.currentThread().getName()+"] "+m; LOG.add(s); System.out.println("SPIKE "+s); }

    static class Item { final Callable<Object> task; final CompletableFuture<Object> f;
        Item(Callable<Object> t){task=t;f=new CompletableFuture<>();} }

    final XComponentContext ctx;
    final XRequestCallback async;
    final ArrayBlockingQueue<Item> queue = new ArrayBlockingQueue<>(64);
    final AtomicBoolean armed = new AtomicBoolean(false);

    RemoteSpike(XComponentContext ctx) throws Exception {
        this.ctx = ctx;
        Object cb = ctx.getServiceManager().createInstanceWithContext("com.sun.star.awt.AsyncCallback", ctx);
        this.async = (XRequestCallback) UnoRuntime.queryInterface(XRequestCallback.class, cb);
        log("AsyncCallback proxy built: " + (async != null));
    }

    @SuppressWarnings("unchecked")
    <T> T submit(Callable<Object> task, long timeoutMs) throws Exception {
        Item it = new Item(task);
        queue.add(it);
        arm();
        try { return (T) it.f.get(timeoutMs, TimeUnit.MILLISECONDS); }
        catch (TimeoutException te) { throw new TimeoutException("office-timeout after "+timeoutMs+"ms"); }
    }

    void arm() { if (armed.compareAndSet(false, true)) async.addCallback(this, null); }

    // delivered ON LO's office thread (via the bridge), triggered by addCallback
    @Override public void notify(Object data) {
        armed.set(false);            // this callback has been consumed
        Item it = queue.poll();
        if (it != null) {
            try { it.f.complete(it.task.call()); }
            catch (Throwable t) { it.f.completeExceptionally(t); }
        }
        // re-arm AFTER the task so the office thread is not re-entered mid-task
        if (!queue.isEmpty()) arm();
    }

    public static void main(String[] args) throws Exception {
        PrintStream out = System.out;
        String url = System.getProperty("spike.url",
                "uno:socket,host=127.0.0.1,port=2002;urp;StarOffice.ComponentContext");
        System.out.println("SPIKE connecting " + url);
        try {
            XComponentContext local = com.sun.star.comp.helper.Bootstrap.createInitialComponentContext(null);
            Object resolver = local.getServiceManager().createInstanceWithContext("com.sun.star.bridge.UnoUrlResolver", local);
            XUnoUrlResolver xur = (XUnoUrlResolver) UnoRuntime.queryInterface(XUnoUrlResolver.class, resolver);
            Object target = xur.resolve(url);
            XComponentContext ctx = (XComponentContext) UnoRuntime.queryInterface(XComponentContext.class, target);
            log("connected to office via bridge");

            RemoteSpike sp = new RemoteSpike(ctx);

            XDesktop desktop = (XDesktop) UnoRuntime.queryInterface(XDesktop.class,
                    ctx.getServiceManager().createInstanceWithContext("com.sun.star.frame.Desktop", ctx));
            PropertyValue hidden = new PropertyValue(); hidden.Name="Hidden"; hidden.Value=Boolean.TRUE;
            final XTextDocument doc = (XTextDocument) UnoRuntime.queryInterface(XTextDocument.class,
                    ((XComponentLoader) UnoRuntime.queryInterface(XComponentLoader.class, desktop))
                            .loadComponentFromURL("private:factory/swriter","_blank",0,new PropertyValue[]{hidden}));
            log("doc open: " + doc.getURL());

            // ---- PING: marshal a UNO read from this (blue) thread to the office thread ----
            String r = sp.submit(() -> {
                int len = doc.getText().getString().length();
                return "uno-read-ok url="+doc.getURL()+" textLen="+len;
            }, 5000);
            out.println("PING_RESULT " + r);

            // ---- WRITE proof: marshal a UNO edit (insert text) onto the office thread ----
            String w = sp.submit(() -> {
                doc.getText().insertString(doc.getText().getStart(),
                        "hello-from-office-thread", false);
                return "now textLen=" + doc.getText().getString().length();
            }, 5000);
            out.println("WRITE_RESULT " + w);

            // ---- WATCHDOG: office task sleeps 5s; caller timeout 1.5s must fire first (R6) ----
            long t0 = System.nanoTime();
            try {
                sp.submit(() -> { Thread.sleep(5000); return "should-not-return-first"; }, 1500);
                out.println("SLOW_RESULT returned-ok (NO watchdog) <-- BAD");
            } catch (TimeoutException te) {
                long ms = (System.nanoTime()-t0)/1_000_000;
                out.println("SLOW_RESULT " + te.getMessage() + " elapsedMs=" + ms + " (watchdog OK)");
            }

            // ---- CONCURRENT hammer from 8 blue threads, each marshalling one op ----
            int N = 8; Thread[] ts = new Thread[N];
            final java.util.concurrent.atomic.AtomicInteger ok = new java.util.concurrent.atomic.AtomicInteger();
            final java.util.concurrent.atomic.AtomicInteger err = new java.util.concurrent.atomic.AtomicInteger();
            for (int i=0;i<N;i++){ final int id=i;
                ts[i]=new Thread(()->{ try { sp.submit(()->("op"+id+" len="+doc.getText().getString().length()),5000); ok.incrementAndGet(); }
                                       catch(Throwable t){ err.incrementAndGet(); } },"hammer-"+id); }
            for (Thread t:ts) t.start();
            for (Thread t:ts) t.join();
            out.println("CONCURRENT_RESULT ok="+ok+" err="+err+" (all serialised on office thread)");

            // office thread still alive/usable after the slow task and hammer?
            String alive = sp.submit(()->"office-alive textLen="+doc.getText().getString().length(), 5000);
            out.println("ALIVE_RESULT " + alive);

            out.println("DONE");
        } catch (Throwable t) {
            out.println("FATAL " + t);
            t.printStackTrace(out);
        }
    }
}
