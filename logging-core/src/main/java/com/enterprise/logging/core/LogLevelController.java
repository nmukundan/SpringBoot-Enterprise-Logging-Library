package com.enterprise.logging.core;

import com.enterprise.logging.api.LogLevel;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One runtime-local, atomically published level configuration. Reads on the
 * producer path need no lock; administrative updates copy the small override map.
 */
final class LogLevelController {
    private record State(LogLevel threshold, Map<String, LogLevel> overrides) {}

    private final AtomicReference<State> state;

    LogLevelController(LogLevel threshold) {
        state = new AtomicReference<>(new State(Objects.requireNonNull(threshold, "threshold"), Map.of()));
    }

    LogLevel threshold() {
        return state.get().threshold();
    }

    LogLevel effectiveThreshold(String name) {
        State snapshot = state.get();
        return snapshot.overrides().getOrDefault(name, snapshot.threshold());
    }

    void setThreshold(LogLevel threshold) {
        Objects.requireNonNull(threshold, "threshold");
        state.updateAndGet(old -> new State(threshold, old.overrides()));
    }

    void setLoggerThreshold(String name, LogLevel threshold) {
        LogEventCapture.requireName(name, "name");
        Objects.requireNonNull(threshold, "threshold");
        state.updateAndGet(old -> {
            if (!old.overrides().containsKey(name) && old.overrides().size() >= 1024) {
                throw new IllegalStateException("Maximum named log-level overrides reached");
            }
            Map<String, LogLevel> overrides = new HashMap<>(old.overrides());
            overrides.put(name, threshold);
            return new State(old.threshold(), Map.copyOf(overrides));
        });
    }

    void clearLoggerThreshold(String name) {
        LogEventCapture.requireName(name, "name");
        state.updateAndGet(old -> {
            if (!old.overrides().containsKey(name)) {
                return old;
            }
            Map<String, LogLevel> overrides = new HashMap<>(old.overrides());
            overrides.remove(name);
            return new State(old.threshold(), Map.copyOf(overrides));
        });
    }
}
