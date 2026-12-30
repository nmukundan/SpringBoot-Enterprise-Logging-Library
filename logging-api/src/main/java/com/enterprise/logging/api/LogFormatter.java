package com.enterprise.logging.api;

/**
 * Strategy for rendering an immutable logging event. Implementations must
 * be safe for concurrent use and return a single line without a terminator.
 * Untrusted values must be escaped rather than inserted as raw line breaks.
 */
@FunctionalInterface
public interface LogFormatter {
    String format(LogEvent event);
}
