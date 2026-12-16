package com.haarer.spike;
import com.sun.star.bridge.XUnoUrlResolver;
import com.sun.star.uno.UnoRuntime;
import com.sun.star.uno.XComponentContext;
import com.sun.star.lang.XMultiComponentFactory;
public class Instantiate2 {
  public static void main(String[] a) throws Exception {
    String url="uno:socket,host=127.0.0.1,port=2005;urp;StarOffice.ComponentContext";
    XComponentContext local=com.sun.star.comp.helper.Bootstrap.createInitialComponentContext(null);
    Object r=local.getServiceManager().createInstanceWithContext("com.sun.star.bridge.UnoUrlResolver",local);
    XComponentContext ctx=(XComponentContext)UnoRuntime.queryInterface(XComponentContext.class,
      ((XUnoUrlResolver)UnoRuntime.queryInterface(XUnoUrlResolver.class,r)).resolve(url));
    System.out.println("connected");
    try { ctx.getServiceManager().createInstanceWithContext("com.haarer.lomcp.BootJob",ctx);
          System.out.println("create OK"); }
    catch (com.sun.star.loader.CannotActivateFactoryException e) {
          System.out.println("Reason: "+e.Reason);
          if (e.Reason instanceof Throwable) ((Throwable)e.Reason).printStackTrace(System.out);
    } catch (Throwable t){ System.out.println("other: "+t); t.printStackTrace(System.out);}
  }
}
