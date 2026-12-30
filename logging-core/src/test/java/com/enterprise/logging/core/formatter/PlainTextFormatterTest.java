package com.enterprise.logging.core.formatter;

import com.enterprise.logging.api.ExceptionDetails;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PlainTextFormatterTest {

    private final PlainTextFormatter formatter = new PlainTextFormatter();

    @Test
    void rendersHumanReadableEventWithContext() {
        LogEvent event = new LogEvent(Instant.EPOCH, LogLevel.INFO, "policy-service",
                "PolicyService", "main", "Created", Map.of("requestId", "REQ-123"), null);

        assertEquals("1970-01-01T00:00:00Z [INFO] service=\"policy-service\" logger=\"PolicyService\""
                + " thread=\"main\" message=\"Created\" context={\"requestId\":\"REQ-123\"}",
                formatter.format(event));
    }

    @Test
    void preventsRawLineBreaksInMessageAndExceptionMetadata() {
        LogEvent event = new LogEvent(Instant.EPOCH, LogLevel.ERROR, "policy-service",
                "PolicyService", "main", "Failed\nINFO forged", Map.of("key", "value\r"),
                new ExceptionDetails("Failure", "bad\nrequest"));

        String line = formatter.format(event);

        assertTrue(line.contains("message=\"Failed\\nINFO forged\""));
        assertTrue(line.contains("context={\"key\":\"value\\r\"}"));
        assertTrue(line.contains("exception={\"type\":\"Failure\",\"message\":\"bad\\nrequest\"}"));
        assertFalse(line.contains("\n"));
        assertFalse(line.contains("\r"));
    }
}
