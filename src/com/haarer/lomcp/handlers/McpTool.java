package com.haarer.lomcp.handlers;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface McpTool {
    String name();
    String description() default "";
    /**
     * true for tools that mutate the document (any UNO write). Write-tier tools
     * are additionally serialized by {@code McpProtocolHandler} on the HTTP side
     * so concurrent calls answer with a structured {@code write-busy} instead of
     * piling up on the single office thread. Reads stay un-gated on the Java
     * side; note the {@code OfficeDispatcher} still serializes every UNO touch
     * onto LibreOffice's single office/UI thread (R1) regardless of this flag.
     */
    boolean write() default false;
}
