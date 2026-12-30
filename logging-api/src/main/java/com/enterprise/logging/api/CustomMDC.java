package com.enterprise.logging.api;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;

/**
 * Dependency-free mapped diagnostic context for the current thread.
 * Values must be safe to include in logs; do not put credentials, tokens
 * or unnecessary personal data here. Redaction is a later milestone.
 *
 * Context is shared by loggers on the current thread, but it is not
 * automatically inherited by other threads or propagated across services.
 */
public final class CustomMDC {

    // Each thread holds an immutable map; updates replace the map rather
    // than mutating a snapshot that an earlier event may still reference.
    private static final ThreadLocal<Map<String, String>> CONTEXT = new ThreadLocal<>();

    private CustomMDC() {}

    public static void put(String key, String value) {
        requireKey(key);
        Objects.requireNonNull(value, "value");
        Map<String, String> updated = new HashMap<>(snapshot());
        updated.put(key, value);
        install(Map.copyOf(updated));
    }

    public static String get(String key) {
        requireKey(key);
        return snapshot().get(key);
    }

    public static void remove(String key) {
        requireKey(key);
        Map<String, String> previous = snapshot();
        if (previous.containsKey(key)) {
            Map<String, String> updated = new HashMap<>(previous);
            updated.remove(key);
            install(Map.copyOf(updated));
        }
    }

    /** Remove the current thread's context, especially on pooled workers. */
    public static void clear() {
        CONTEXT.remove();
    }

    /**
     * Returns a stable, immutable snapshot. Later changes to the thread's
     * context cannot affect the returned map.
     */
    public static Map<String, String> snapshot() {
        Map<String, String> current = CONTEXT.get();
        return current == null ? Map.of() : current;
    }

    /** Replace the context with a defensive immutable copy. */
    public static void setContextMap(Map<String, String> context) {
        install(validatedCopy(context));
    }

    /**
     * Replace context for a block and restore the preceding map on close.
     * Use scopes on their creating thread, in LIFO order, with
     * try-with-resources.
     */
    public static Scope withContext(Map<String, String> context) {
        Map<String, String> replacement = validatedCopy(context);
        Map<String, String> previous = snapshot();
        Scope scope = new Scope(previous);
        install(replacement);
        return scope;
    }

    /** Temporarily add or override a single key, keeping all other keys. */
    public static Scope withValue(String key, String value) {
        requireKey(key);
        Objects.requireNonNull(value, "value");
        Map<String, String> previous = snapshot();
        Map<String, String> updated = new HashMap<>(previous);
        updated.put(key, value);
        Scope scope = new Scope(previous);
        install(Map.copyOf(updated));
        return scope;
    }

    /**
     * Capture the submitting thread's context now. At execution, replace
     * the worker's context and restore its previous state even on failure.
     */
    public static Runnable wrap(Runnable task) {
        Objects.requireNonNull(task, "task");
        Map<String, String> captured = snapshot();
        return () -> {
            try (Scope ignored = withContext(captured)) {
                task.run();
            }
        };
    }

    /** Callable equivalent of wrap, including return values and exceptions. */
    public static <T> Callable<T> wrapCallable(Callable<T> task) {
        Objects.requireNonNull(task, "task");
        Map<String, String> captured = snapshot();
        return () -> {
            try (Scope ignored = withContext(captured)) {
                return task.call();
            }
        };
    }

    /**
     * An Executor decorator that captures context at each execute call,
     * not when the decorator is created. The caller still owns the delegate.
     */
    public static Executor contextualExecutor(Executor delegate) {
        Objects.requireNonNull(delegate, "delegate");
        return task -> delegate.execute(wrap(task));
    }

    private static Map<String, String> validatedCopy(Map<String, String> context) {
        Map<String, String> copy = Map.copyOf(Objects.requireNonNull(context, "context"));
        copy.keySet().forEach(CustomMDC::requireKey);
        return copy;
    }

    private static void requireKey(String key) {
        Objects.requireNonNull(key, "key");
        if (key.isBlank()) {
            throw new IllegalArgumentException("MDC key must not be blank");
        }
    }

    private static void install(Map<String, String> context) {
        if (context.isEmpty()) {
            CONTEXT.remove();
        } else {
            CONTEXT.set(context);
        }
    }

    /**
     * Thread-confined restoration handle. Nested scopes must be closed in
     * reverse creation order; use try-with-resources to ensure this.
     */
    public static final class Scope implements AutoCloseable {
        private final Thread owner = Thread.currentThread();
        private Map<String, String> previous;
        private boolean closed;

        private Scope(Map<String, String> previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (Thread.currentThread() != owner) {
                throw new IllegalStateException("MDC scope must close on its creating thread");
            }
            if (closed) {
                return;
            }
            install(previous);
            previous = Map.of();
            closed = true;
        }
    }
}
