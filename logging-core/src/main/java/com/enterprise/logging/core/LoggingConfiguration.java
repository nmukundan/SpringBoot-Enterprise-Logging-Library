package com.enterprise.logging.core;

import com.enterprise.logging.api.LogLevel;

import java.util.Objects;

/**
 * Immutable startup configuration. A managed runtime initializes its own
 * mutable level controller from this threshold; this record never changes.
 */
public record LoggingConfiguration(String serviceName, LogLevel threshold,
                                   LogSecurityConfiguration security) {

    public LoggingConfiguration {
        Objects.requireNonNull(serviceName, "serviceName");
        if (serviceName.isBlank()) {
            throw new IllegalArgumentException("serviceName must not be blank");
        }
        Objects.requireNonNull(threshold, "threshold");
        Objects.requireNonNull(security, "security");
    }

    public LoggingConfiguration(String serviceName, LogLevel threshold) {
        this(serviceName, threshold, LogSecurityConfiguration.defaults());
    }
}
