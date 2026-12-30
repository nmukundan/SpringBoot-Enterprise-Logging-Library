package com.enterprise.logging.api;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * An immutable snapshot of a logging call, suitable for later handoff to a
 * background dispatcher. Contains no references to a mutable Throwable or
 * caller-owned context map.
 *
 * Context captures the producer thread's MDC at event creation. Built-in
 * loggers sanitize and bound fields before constructing this record; direct
 * callers of this low-level record are responsible for sanitization.
 */
public record LogEvent(
        Instant timestamp,
        LogLevel level,
        String serviceName,
        String loggerName,
        String threadName,
        String message,
        Map<String, String> context,
        ExceptionDetails exception) {

    public LogEvent {
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(serviceName, "serviceName");
        Objects.requireNonNull(loggerName, "loggerName");
        Objects.requireNonNull(threadName, "threadName");
        Objects.requireNonNull(message, "message");
        context = Map.copyOf(Objects.requireNonNull(context, "context"));
        // exception is intentionally nullable for ordinary log messages.
    }
}
