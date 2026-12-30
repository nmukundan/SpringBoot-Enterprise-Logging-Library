package com.enterprise.logging.api;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LogEventTest {

    @Test
    void defensivelyCopiesContextAndExposesAnUnmodifiableMap() {
        Map<String, String> context = new HashMap<>();
        context.put("requestId", "REQ-123");

        LogEvent event = new LogEvent(Instant.EPOCH, LogLevel.INFO, "policy-service",
                "PolicyService", "worker-1", "Creating policy", context, null);

        context.put("requestId", "REQ-456");
        context.put("newKey", "newValue");

        assertEquals(Map.of("requestId", "REQ-123"), event.context());
        assertThrows(UnsupportedOperationException.class,
                () -> event.context().put("requestId", "REQ-789"));
    }

    @Test
    void retainsImmutableMetadataAndOptionalExceptionDetails() {
        Instant timestamp = Instant.parse("2025-01-01T12:00:00Z");
        ExceptionDetails exception = new ExceptionDetails("java.lang.IllegalStateException", null);
        LogEvent event = new LogEvent(timestamp, LogLevel.ERROR, "claims-service",
                "ClaimsService", "worker-2", "Request failed", Map.of(), exception);

        assertEquals(timestamp, event.timestamp());
        assertEquals(LogLevel.ERROR, event.level());
        assertEquals("claims-service", event.serviceName());
        assertEquals("ClaimsService", event.loggerName());
        assertEquals("worker-2", event.threadName());
        assertEquals("Request failed", event.message());
        assertEquals(exception, event.exception());
        assertNull(event.exception().message());
    }

    @Test
    void rejectsMissingRequiredMessageOrContext() {
        assertThrows(NullPointerException.class, () -> new LogEvent(Instant.EPOCH,
                LogLevel.INFO, "policy", "logger", "worker", null, Map.of(), null));
        assertThrows(NullPointerException.class, () -> new LogEvent(Instant.EPOCH,
                LogLevel.INFO, "policy", "logger", "worker", "message", null, null));
    }
}
