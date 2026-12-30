package com.enterprise.logging.core;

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
 * directly; use the opt-in asynchronous runtime for background delivery.
 */
public final class SynchronousLogger implements Logger {

    private final String serviceName;
    private final String name;
    private final LogLevelController levels;
    private final Consumer<LogEvent> sink;
    private final Clock clock;
    private final LogSecurityConfiguration security;
    private final AtomicLong sinkFailureCount = new AtomicLong();

    public SynchronousLogger(String serviceName, String name, LogLevel threshold,
                             Consumer<LogEvent> sink) {
        this(serviceName, name, threshold, sink, Clock.systemUTC());
    }

    public SynchronousLogger(String serviceName, String name, LogLevel threshold,
                             Consumer<LogEvent> sink, Clock clock) {
        this(serviceName, name, threshold, sink, clock, LogSecurityConfiguration.defaults());
    }

    public SynchronousLogger(String serviceName, String name, LogLevel threshold,
                             Consumer<LogEvent> sink, Clock clock, LogSecurityConfiguration security) {
        this(serviceName, name, new LogLevelController(threshold), sink, clock, security);
    }

    // Managed loggers share the runtime's level controller.
    SynchronousLogger(String serviceName, String name, LogLevelController levels,
                      Consumer<LogEvent> sink, Clock clock, LogSecurityConfiguration security) {
        this.serviceName = LogEventCapture.requireName(serviceName, "serviceName");
        this.name = LogEventCapture.requireName(name, "name");
        this.levels = Objects.requireNonNull(levels, "levels");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.security = Objects.requireNonNull(security, "security");
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean isEnabled(LogLevel level) {
        return Objects.requireNonNull(level, "level").isAtLeast(levels.effectiveThreshold(name));
    }

    @Override
    public void log(LogLevel level, String message, Throwable throwable) {
        // Do not allocate an event, capture MDC/exception metadata or call the
        // sink for a disabled level.
        if (!isEnabled(level)) {
            return;
        }

        LogEvent event = LogEventCapture.capture(clock, level, serviceName, name, message, throwable, security);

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

}
