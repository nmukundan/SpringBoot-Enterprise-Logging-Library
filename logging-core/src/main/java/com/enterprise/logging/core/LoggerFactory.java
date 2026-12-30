package com.enterprise.logging.core;

import com.enterprise.logging.api.Logger;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Application-scoped factory and registry. One named Logger is reused within
 * a runtime, rather than creating a separate destination for each class.
 * Use stable class or component names, not request IDs or user-controlled names.
 */
public final class LoggerFactory {

    private final ConcurrentHashMap<String, Logger> loggers = new ConcurrentHashMap<>();
    private final Function<String, Logger> creator;
    private final BooleanSupplier runtimeClosed;

    LoggerFactory(Function<String, Logger> creator, BooleanSupplier runtimeClosed) {
        this.creator = Objects.requireNonNull(creator, "creator");
        this.runtimeClosed = Objects.requireNonNull(runtimeClosed, "runtimeClosed");
    }

    public Logger getLogger(Class<?> type) {
        return getLogger(Objects.requireNonNull(type, "type").getName());
    }

    public Logger getLogger(String name) {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (runtimeClosed.getAsBoolean()) {
            throw new IllegalStateException("Logging runtime is closed");
        }

        // Atomic lookup/creation. Concurrent requests for the same name
        // receive the same instance within this runtime.
        return loggers.computeIfAbsent(name, creator);
    }
}
