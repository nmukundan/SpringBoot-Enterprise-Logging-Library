package com.enterprise.logging.core;

import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;

import java.time.Clock;
import java.util.Objects;

/**
 * Captures events on the calling (producer) thread and hands them to the
 * runtime's shared dispatcher. The producer never performs appender I/O,
 * but a configured backpressure policy may make it wait for queue capacity.
 */
public final class AsyncLogger implements Logger {

    private final String serviceName;
    private final String name;
    private final LogLevelController levels;
    private final LogDispatcher dispatcher;
    private final Clock clock;
    private final LogSecurityConfiguration security;

    // Created by the managed runtime: named loggers share one dispatcher.
    AsyncLogger(String serviceName, String name, LogLevelController levels,
                LogDispatcher dispatcher, Clock clock, LogSecurityConfiguration security) {
        this.serviceName = LogEventCapture.requireName(serviceName, "serviceName");
        this.name = LogEventCapture.requireName(name, "name");
        this.levels = Objects.requireNonNull(levels, "levels");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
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
        if (!isEnabled(level)) {
            return;
        }

        LogEvent event = LogEventCapture.capture(clock, level, serviceName, name, message, throwable, security);
        // Admission/drop counters belong to the shared dispatcher; a successful
        // call does not guarantee that the destination has written the event.
        dispatcher.enqueue(event);
    }
}
