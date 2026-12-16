package com.haarer.lomcp.dispatch;

import java.util.concurrent.Callable;

/** Pass-through {@link Marshaller} for offline unit tests: runs the task on the
 *  calling thread, no UNO, no office thread. Lets the whole JSON/Groovy pipeline
 *  be tested without LibreOffice (R7/verification offline gate). */
public class DirectMarshaller implements Marshaller {
    @Override
    public <T> T call(Callable<T> task, long timeoutMillis) throws Exception {
        return task.call();
    }
}
