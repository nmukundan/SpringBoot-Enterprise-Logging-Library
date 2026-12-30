package com.enterprise.logging.core;

import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.ExceptionDetails;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * First concrete Core Java logger. It filters on the calling thread, captures
 * an immutable event and invokes the configured event consumer synchronously.
 *
 * The consumer must be thread-safe if this logger is used concurrently.
 * It must not recursively log through this logger. A slow consumer delays the
 * caller. Appender implements Consumer, so built-in appenders can be used
 * directly; asynchronous dispatch remains a later milestone.
 */
public final class SynchronousLogger implements Logger {

    private final String serviceName;
    private final String name;
    private final LogLevel threshold;
    private final Consumer<LogEvent> sink;
    private final Clock clock;
    private final AtomicLong sinkFailureCount = new AtomicLong();

    public SynchronousLogger(String serviceName, String name, LogLevel threshold,
                             Consumer<LogEvent> sink) {
        this(serviceName, name, threshold, sink, Clock.systemUTC());
    }

    public SynchronousLogger(String serviceName, String name, LogLevel threshold,
                             Consumer<LogEvent> sink, Clock clock) {
        this.serviceName = requireName(serviceName, "serviceName");
        this.name = requireName(name, "name");
        this.threshold = Objects.requireNonNull(threshold, "threshold");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean isEnabled(LogLevel level) {
        return Objects.requireNonNull(level, "level").isAtLeast(threshold);
    }

    @Override
    public void log(LogLevel level, String message, Throwable throwable) {
        // Do not allocate an event, capture MDC/exception metadata or call the
        // sink for a disabled level.
        if (!isEnabled(level)) {
            return;
        }

        LogEvent event = new LogEvent(
                clock.instant(),
                level,
                serviceName,
                name,
                Thread.currentThread().getName(),
                message,
                CustomMDC.snapshot(),
                throwable == null ? null : new ExceptionDetails(
                        throwable.getClass().getName(), throwable.getMessage()));

        try {
            sink.accept(event);
        } catch (RuntimeException sinkFailure) {
            // Keep ordinary sink failures from escaping into business code.
            // No recursive logging, unbounded retries or secret-bearing diagnostics.
            sinkFailureCount.incrementAndGet();
        }
    }

    /**
     * Number of events for which the sink threw a RuntimeException.
     * A failed call is not retried, and delivery cannot be guaranteed.
     */
    public long getSinkFailureCount() {
        return sinkFailureCount.get();
    }

    private static String requireName(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }
}
