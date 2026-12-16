package com.haarer.lomcp;

import com.sun.star.task.XJob;
import com.sun.star.beans.NamedValue;
import com.sun.star.lang.XServiceInfo;
import com.sun.star.lang.XMultiServiceFactory;
import com.sun.star.lang.XSingleServiceFactory;
import com.sun.star.registry.XRegistryKey;
import com.sun.star.comp.loader.FactoryHelper;
import com.sun.star.lib.uno.helper.WeakBase;
import com.sun.star.uno.XComponentContext;
import com.sun.star.uno.UnoRuntime;
import com.sun.star.awt.XCallback;
import com.sun.star.awt.XRequestCallback;
import com.sun.star.frame.XDesktop;
import com.sun.star.frame.XComponentLoader;
import com.sun.star.beans.PropertyValue;
import com.sun.star.text.XTextDocument;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * M-A0 spike: prove Topology A boot.
 *  (1) passive XML registration (.components + loader Java2) instantiates this at
 *  (2) Jobs OnStartApp -> JobExecutor.createInstance(service) -> execute() runs,
 *  (3) execute() boots a resident HttpServer + office-thread dispatcher in-process,
 *  (4) an HTTP request marshals a real UNO read back onto the office thread.
 */
public class BootJob extends WeakBase implements XJob, XServiceInfo {

    static final String IMPL = "com.haarer.lomcp.BootJob";
    static final String SVC  = "com.haarer.lomcp.BootJob";
    static final Path MARKER = Paths.get("/tmp/ma0/job.marker");

    // ---- static component operations (Java2 loader) ----
    public static XSingleServiceFactory __getServiceFactory(String implName,
            XMultiServiceFactory mf, XRegistryKey key) {
        XSingleServiceFactory f = null;
        if (implName.equals(IMPL))
            f = FactoryHelper.getServiceFactory(BootJob.class, SVC, mf, key);
        return f;
    }
    public static boolean __writeRegistryServiceInfo(XRegistryKey key) {
        return FactoryHelper.writeRegistryServiceInfo(IMPL, SVC, key);
    }

    static final java.util.List<String> LOG = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    static void log(String m){ String s="["+Thread.currentThread().getName()+"] "+m; LOG.add(s);
        System.err.println("MA0 "+s);
        try{ Files.write(Paths.get("/tmp/ma0/job.log"),(s+"\n").getBytes(),
            StandardOpenOption.CREATE,StandardOpenOption.APPEND);}catch(Throwable ig){} }

    private final XComponentContext ctx;

    // the loader looks for an (XComponentContext) or (XMultiServiceFactory) ctor
    public BootJob(XComponentContext ctx) { this.ctx = ctx; log("CTOR(XComponentContext)"); }
    public BootJob(XMultiServiceFactory mf) { this.ctx = null; log("CTOR(XMultiServiceFactory)"); }

    // XJob — called by JobExecutor on the app thread at OnStartApp
    @Override public Object execute(NamedValue[] args) {
        try {
            Files.write(MARKER, ("execute() thread="+Thread.currentThread().getName()+"\n").getBytes());
            log("execute() start");
            XComponentContext c = ctx;
            if (c == null) { Files.write(Paths.get("/tmp/ma0/ctx.warn"), "context null\n".getBytes()); c = null; }
            Dispatcher d = new Dispatcher(c);
            // open a doc to have something to read
            XDesktop desktop = (XDesktop) UnoRuntime.queryInterface(XDesktop.class,
                c.getServiceManager().createInstanceWithContext("com.sun.star.frame.Desktop", c));
            PropertyValue hidden = new PropertyValue(); hidden.Name="Hidden"; hidden.Value=Boolean.TRUE;
            final XTextDocument doc = (XTextDocument) UnoRuntime.queryInterface(XTextDocument.class,
                ((XComponentLoader) UnoRuntime.queryInterface(XComponentLoader.class, desktop))
                    .loadComponentFromURL("private:factory/swriter","_blank",0,new PropertyValue[]{hidden}));
            log("doc url="+doc.getURL());
            int port = 18765;
            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            http.createContext("/health", ex -> respond(ex,200,"{\"status\":\"ok\"}"));
            http.createContext("/ping", ex -> {
                try {
                    String r = d.submit(() -> "uno-read-ok textLen="+doc.getText().getString().length(), 5000);
                    respond(ex,200,"{\"ok\":true,\"result\":\""+r+"\"}");
                } catch (Exception e) { respond(ex,504,"{\"ok\":false,\"error\":\""+e+"\"}"); }
            });
            http.setExecutor(Executors.newFixedThreadPool(2));
            http.start();
            Files.write(Paths.get("/tmp/ma0/http.marker"),("http:"+port+"\n").getBytes());
            log("HttpServer up on 127.0.0.1:"+port);
        } catch (Throwable t) { log("execute FAILED "+t); java.io.StringWriter w=new java.io.StringWriter(); t.printStackTrace(new java.io.PrintWriter(w));
            try { Files.write(Paths.get("/tmp/ma0/job.err"), w.toString().getBytes()); } catch (Exception ig) {} }
        return null;   // must return quickly; server is resident
    }

    static void respond(HttpExchange ex,int code,String body) throws java.io.IOException {
        byte[] b=body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type","application/json");
        ex.sendResponseHeaders(code,b.length);
        try(OutputStream os=ex.getResponseBody()){os.write(b);} }

    // XServiceInfo
    @Override public String getImplementationName(){ return IMPL; }
    @Override public boolean supportsService(String s){ return SVC.equals(s); }
    @Override public String[] getSupportedServiceNames(){ return new String[]{SVC}; }

    // ---- office-thread dispatcher (identical proven pattern) ----
    static class Item { final Callable<Object> task; final CompletableFuture<Object> f;
        Item(Callable<Object> t){task=t;f=new CompletableFuture<>();} }
    static class Dispatcher extends WeakBase implements XCallback {
        final XRequestCallback async; final ArrayBlockingQueue<Item> queue=new ArrayBlockingQueue<>(64);
        final AtomicBoolean armed=new AtomicBoolean(false);
        Dispatcher(XComponentContext c) throws Exception {
            Object cb=c.getServiceManager().createInstanceWithContext("com.sun.star.awt.AsyncCallback",c);
            async=(XRequestCallback)UnoRuntime.queryInterface(XRequestCallback.class,cb);
            log("Dispatcher AsyncCallback="+async);
        }
        @SuppressWarnings("unchecked") <T> T submit(Callable<Object> t,long ms) throws Exception {
            Item it=new Item(t); queue.add(it); arm();
            try{return (T)it.f.get(ms,TimeUnit.MILLISECONDS);}catch(TimeoutException e){throw new TimeoutException("office-timeout");} }
        void arm(){ if(armed.compareAndSet(false,true)) async.addCallback(this,null); }
        @Override public void notify(Object d){ armed.set(false); Item it=queue.poll();
            if(it!=null){try{it.f.complete(it.task.call());}catch(Throwable t){it.f.completeExceptionally(t);}}
            if(!queue.isEmpty()) arm(); }
    }
}
