package com.enterprise.logging.core;

import com.enterprise.logging.api.CustomMDC;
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
                            String loggerName, String message, Throwable throwable,
                            LogSecurityConfiguration security) {
        return new LogEvent(
                clock.instant(),
                level,
                metadata(serviceName),
                metadata(loggerName),
                metadata(Thread.currentThread().getName()),
                SensitiveDataMasker.sanitize(Objects.requireNonNull(message, "message"), security.maxMessageChars()),
                SensitiveDataMasker.context(CustomMDC.snapshot(), security),
                ExceptionSnapshot.capture(throwable, security));
    }

    private static String metadata(String value) {
        return SensitiveDataMasker.sanitize(value, LogSecurityConfiguration.MAX_METADATA_CHARS);
    }

    static String requireName(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }
}
