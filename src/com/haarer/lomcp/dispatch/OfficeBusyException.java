package com.haarer.lomcp.dispatch;

/** Thrown by {@link Marshaller} when the office thread does not service a task
 *  before its timeout. Mapped by the scanner to a structured {@code office-timeout}
 *  tool error so a wedged document never hangs the caller (R6). */
public class OfficeBusyException extends Exception {
    public OfficeBusyException(String message) { super(message); }
}
