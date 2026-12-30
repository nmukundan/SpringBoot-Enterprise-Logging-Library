package com.enterprise.logging.api;

import java.util.Objects;

/**
 * Severity levels from least to most severe.
 */
public enum LogLevel {
    TRACE(10),
    DEBUG(20),
    INFO(30),
    WARN(40),
    ERROR(50);

    private final int severity;

    LogLevel(int severity) {
        this.severity = severity;
    }

    /**
     * Returns whether this event meets the configured minimum severity.
     */
    public boolean isAtLeast(LogLevel threshold) {
        return severity >= Objects.requireNonNull(threshold, "threshold").severity;
    }
}
