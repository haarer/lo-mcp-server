package com.haarer.lomcp.dispatch;

import com.sun.star.awt.XCallback;
import com.sun.star.awt.XRequestCallback;
import com.sun.star.lang.XMultiComponentFactory;
import com.sun.star.lib.uno.helper.WeakBase;
import com.sun.star.uno.UnoRuntime;
import com.sun.star.uno.XComponentContext;

import com.haarer.lomcp.OfficeLog;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The §4 heart. Marshals every UNO closure from an HTTP worker thread onto
 * LibreOffice's single office/UI thread and runs it there, returning the result.
 *
 * Mechanism (proven in M0/M-A0): {@code com.sun.star.awt.AsyncCallback}'s
 * {@code addCallback} schedules {@link #notify(Object)} to be delivered on the
 * office thread (the VCL message loop, including headless). Only ONE callback is
 * in flight at a time (the {@code armed} flag), which serializes UNO access — the
 * office thread is single-threaded under SolarMutex regardless.
 *
 * The office thread executes {@code task.call()} directly inside {@code notify}.
 * A task that blocks the office thread therefore also stalls every queued task
 * behind it (this is correct-by-construction for UNO safety, but it means a wedged
 * document must not hang the CALLER). The caller's {@code get(timeout)} bounds
 * that: on overrun it throws {@link OfficeBusyException} so the HTTP request
 * answers with a structured {@code office-timeout} while the office keeps running
 * the task — the SessionGuard analogue, but applied to the office thread.
 *
 * Correct-by-construction rule inherited from M0: clear {@code armed} at the very
 * top of {@code notify} (so a task that times out on the caller but later
 * completes can never starve the queue), run the task, then re-arm.
 *
 * <p>Extends {@link WeakBase}: required for the UNO bridge to accept {@code this}
 * as the callback proxy (a plain object throws
 * "Object instance does not represent UNO value").
 */
public class OfficeDispatcher extends WeakBase implements Marshaller, XCallback {

    private static final int QUEUE_CAPACITY = 256;

    private final XRequestCallback async;
    private final ArrayBlockingQueue<Item> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicBoolean armed = new AtomicBoolean(false);

    private static final class Item {
        final Callable<Object> task;
        final CompletableFuture<Object> future = new CompletableFuture<>();
        Item(Callable<Object> task) { this.task = task; }
    }

    public OfficeDispatcher(XComponentContext ctx) throws Exception {
        XMultiComponentFactory smgr = ctx.getServiceManager();
        Object cb = smgr.createInstanceWithContext("com.sun.star.awt.AsyncCallback", ctx);
        this.async = (XRequestCallback) UnoRuntime.queryInterface(XRequestCallback.class, cb);
        if (async == null) throw new IllegalStateException("AsyncCallback service unavailable");
        OfficeLog.info("OfficeDispatcher ready (AsyncCallback proxy built)");
    }

    @Override
    public <T> T call(Callable<T> task, long timeoutMillis) throws Exception {
        @SuppressWarnings("unchecked")
        Item item = new Item((Callable<Object>) task);
        if (!queue.offer(item)) {
            throw new OfficeBusyException("office-queue-full (" + QUEUE_CAPACITY + " pending)");
        }
        arm();
        try {
            @SuppressWarnings("unchecked")
            T r = (T) item.future.get(timeoutMillis, TimeUnit.MILLISECONDS);
            return r;
        } catch (TimeoutException te) {
            // Caller freed; the office may still be running the task. Remove the
            // abandoned item so it isn't executed later (idempotent remove).
            queue.remove(item);
            item.future.completeExceptionally(te);
            throw new OfficeBusyException("office-timeout after " + timeoutMillis + "ms");
        }
    }

    private void arm() {
        if (armed.compareAndSet(false, true)) {
            async.addCallback(this, null);   // null, not new Object(): see skill
        }
    }

    /** Delivered on LibreOffice's office/UI thread via the AsyncCallback. */
    @Override
    public void notify(Object data) {
        armed.set(false);                     // consumed FIRST (M0 rule: never starve)
        Item item = queue.poll();
        if (item != null) {
            try {
                item.future.complete(item.task.call());
            } catch (Throwable t) {
                item.future.completeExceptionally(t);
            }
        }
        if (!queue.isEmpty()) arm();          // re-arm AFTER the task
    }
}
