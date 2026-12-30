package com.enterprise.logging.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LoggerTest {

    @Test
    void allConvenienceMethodsDelegateToCentralOperation() {
        RecordingLogger logger = new RecordingLogger();
        logger.trace("trace");
        logger.debug("debug");
        logger.info("info");
        logger.warn("warn");
        logger.error("error");
        logger.log(LogLevel.INFO, "generic");

        assertEquals(List.of(
                new Entry(LogLevel.TRACE, "trace", null),
                new Entry(LogLevel.DEBUG, "debug", null),
                new Entry(LogLevel.INFO, "info", null),
                new Entry(LogLevel.WARN, "warn", null),
                new Entry(LogLevel.ERROR, "error", null),
                new Entry(LogLevel.INFO, "generic", null)
        ), logger.entries);
    }

    @Test
    void exceptionOverloadsPreserveOriginalThrowable() {
        RecordingLogger logger = new RecordingLogger();
        RuntimeException exception = new RuntimeException("test");
        logger.warn("failed", exception);
        logger.error("failed", exception);
        assertEquals(LogLevel.WARN, logger.entries.get(0).level());
        assertEquals(LogLevel.ERROR, logger.entries.get(1).level());
        assertSame(exception, logger.entries.get(0).throwable());
        assertSame(exception, logger.entries.get(1).throwable());
    }

    private record Entry(LogLevel level, String message, Throwable throwable) {}

    // Deliberately minimal test double, not the production implementation.
    private static final class RecordingLogger implements Logger {
        private final List<Entry> entries = new ArrayList<>();

        @Override
        public String getName() {
            return "test";
        }

        @Override
        public boolean isEnabled(LogLevel level) {
            return true;
        }

        @Override
        public void log(LogLevel level, String message, Throwable throwable) {
            entries.add(new Entry(level, message, throwable));
        }
    }
}
