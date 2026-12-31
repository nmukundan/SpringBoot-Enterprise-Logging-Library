package com.enterprise.logging.api;

import java.util.function.Consumer;

/**
 * Strategy for delivering an event to a destination.
 * Implementations must support concurrent append calls and coordinate
 * append with resource closure where applicable. Delivery failures should
 * be reported as runtime exceptions so the logger can isolate and count them.
 * Implementations must bound their I/O and resource-close operations where
 * possible; Java cannot forcibly stop an uncooperative destination safely.
 * Do not recursively log through the owning runtime or shut it down in callbacks.
 *
 * Extending Consumer preserves interoperability with existing loggers.
 */
@FunctionalInterface
public interface Appender extends Consumer<LogEvent>, AutoCloseable {

    void append(LogEvent event);

    @Override
    default void accept(LogEvent event) {
        append(event);
    }

    @Override
    default void close() {
        // Resource-free appenders need not implement close.
    }
}
