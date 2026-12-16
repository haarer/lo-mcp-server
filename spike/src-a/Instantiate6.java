package com.haarer.spike;

import com.sun.star.bridge.XUnoUrlResolver;
import com.sun.star.uno.UnoRuntime;
import com.sun.star.uno.XComponentContext;
import com.sun.star.lang.XMultiComponentFactory;
import com.sun.star.task.XJob;
import com.sun.star.beans.NamedValue;

/** M-A0 diagnostic: does passive XML registration + Java2 loader instantiate our
 *  component and can we run its XJob.execute() on the office thread? Connects to a
 *  running soffice --accept and calls createInstance + execute. */
public class Instantiate {
    public static void main(String[] a) throws Exception {
        String url="uno:socket,host=127.0.0.1,port=2006;urp;StarOffice.ComponentContext";
        try{
            XComponentContext local=com.sun.star.comp.helper.Bootstrap.createInitialComponentContext(null);
            Object r=local.getServiceManager().createInstanceWithContext("com.sun.star.bridge.UnoUrlResolver",local);
            XUnoUrlResolver xur=(XUnoUrlResolver)UnoRuntime.queryInterface(XUnoUrlResolver.class,r);
            XComponentContext ctx=(XComponentContext)UnoRuntime.queryInterface(XComponentContext.class,xur.resolve(url));
            System.out.println("INST connected");
            XMultiComponentFactory smgr=ctx.getServiceManager();
            Object svc;
            try { svc=smgr.createInstanceWithContext("com.haarer.lomcp.BootJob",ctx); }
            catch(Throwable t){ System.out.println("INST createInstance FAILED: "+t); return; }
            if(svc==null){ System.out.println("INST createInstance returned null"); return; }
            System.out.println("INST createInstance OK class="+svc.getClass().getName());
            XJob job=(XJob)UnoRuntime.queryInterface(XJob.class,svc);
            if(job==null){ System.out.println("INST not an XJob"); return; }
            Object res=job.execute(new NamedValue[]{});
            System.out.println("INST execute returned="+res);
            // give the server a beat to bind, then report
            Thread.sleep(1500);
            try{ java.net.HttpURLConnection c=(java.net.HttpURLConnection)new java.net.URL("http://127.0.0.1:18765/ping").openConnection();
                 c.setConnectTimeout(3000); c.connect();
                 java.io.InputStream is=c.getInputStream(); java.io.ByteArrayOutputStream bo=new java.io.ByteArrayOutputStream();
                 byte[] b=new byte[4096]; int n; while((n=is.read(b))>0) bo.write(b,0,n);
                 System.out.println("INST ping="+new String(bo.toByteArray()));
            }catch(Throwable t){ System.out.println("INST ping FAILED: "+t); }
            System.out.println("INST DONE");
        }catch(Throwable t){ System.out.println("INST FATAL "+t); t.printStackTrace(); }
    }
}
