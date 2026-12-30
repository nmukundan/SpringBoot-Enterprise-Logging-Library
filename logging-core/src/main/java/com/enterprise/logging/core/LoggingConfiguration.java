package com.enterprise.logging.core;

import com.enterprise.logging.api.LogLevel;

import java.util.Objects;

/**
 * Immutable, application-scoped configuration. Dynamic log-level changes
 * are a later milestone.
 */
public record LoggingConfiguration(String serviceName, LogLevel threshold) {

    public LoggingConfiguration {
        Objects.requireNonNull(serviceName, "serviceName");
        if (serviceName.isBlank()) {
            throw new IllegalArgumentException("serviceName must not be blank");
        }
        Objects.requireNonNull(threshold, "threshold");
    }
}
