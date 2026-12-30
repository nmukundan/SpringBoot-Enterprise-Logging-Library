package com.enterprise.logging.core;

import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.ExceptionDetails;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;

import java.time.Clock;
import java.util.Objects;

/**
 * Shared producer-side event capture for synchronous and asynchronous loggers.
 * Event construction must happen before handing it to another thread.
 */
final class LogEventCapture {
    private LogEventCapture() {}

    static LogEvent capture(Clock clock, LogLevel level, String serviceName,
                            String loggerName, String message, Throwable throwable) {
        return new LogEvent(
                clock.instant(),
                level,
                serviceName,
                loggerName,
                Thread.currentThread().getName(),
                message,
                CustomMDC.snapshot(),
                throwable == null ? null : new ExceptionDetails(
                        throwable.getClass().getName(), throwable.getMessage()));
    }

    static String requireName(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }
}
