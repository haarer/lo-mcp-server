package com.haarer.lomcp.dispatch;

import java.util.concurrent.Callable;

/**
 * The blue/red seam. Core classes (transport, protocol, scanner, session) run on
 * HTTP worker threads and NEVER touch UNO; anything UNO must be handed to a
 * {@code Marshaller} to be executed on LibreOffice's single office/UI thread.
 *
 * In production the implementation is {@link OfficeDispatcher} (AsyncCallback).
 * For offline unit tests a pass-through marshaller (run on the calling thread)
 * is injected, so the whole JSON/Groovy pipeline is testable without LibreOffice.
 */
public interface Marshaller {
    /**
     * Runs {@code task} on the office thread and returns its result, bounded by
     * {@code timeoutMillis}. If the office thread does not service the task in
     * time, throws {@link OfficeBusyException} — the caller is freed with a
     * structured error instead of hanging the suite (the SessionGuard analogue).
     */
    <T> T call(Callable<T> task, long timeoutMillis) throws Exception;
}
