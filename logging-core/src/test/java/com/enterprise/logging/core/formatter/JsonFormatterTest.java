package com.enterprise.logging.core.formatter;

import com.enterprise.logging.api.ExceptionDetails;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JsonFormatterTest {

    private final JsonFormatter formatter = new JsonFormatter();

    @Test
    void rendersFullEventAndDeterministicallyOrderedContext() {
        LogEvent event = event("Policy created", Map.of("tenantId", "tenant-1", "requestId", "REQ-123"), null);

        assertEquals("{\"timestamp\":\"1970-01-01T00:00:00Z\",\"level\":\"INFO\","
                + "\"service\":\"policy-service\",\"logger\":\"PolicyService\",\"thread\":\"main\","
                + "\"message\":\"Policy created\",\"context\":{\"requestId\":\"REQ-123\",\"tenantId\":\"tenant-1\"},"
                + "\"exception\":null}", formatter.format(event));
    }

    @Test
    void escapesQuotesBackslashesControlsAndAllContextFields() {
        String message = "Quote=\" slash=\\ \b\f\n\r\t" + (char) 0;
        LogEvent event = event(message, Map.of("key\n\"", "value\r\\"),
                new ExceptionDetails("Failure", "bad\n\"request"));
        String json = formatter.format(event);

        assertTrue(json.contains("\"message\":\"Quote=\\\" slash=\\\\ \\b\\f\\n\\r\\t\\u0000\""));
        assertTrue(json.contains("\"context\":{\"key\\n\\\"\":\"value\\r\\\\\"}"));
        assertTrue(json.contains("\"exception\":{\"type\":\"Failure\",\"message\":\"bad\\n\\\"request\"}"));
        assertFalse(json.contains("\n"));
        assertFalse(json.contains("\r"));
        assertFalse(json.contains("\t"));
    }

    @Test
    void escapesMetadataFieldsNotOnlyTheMessage() {
        LogEvent event = new LogEvent(Instant.EPOCH, LogLevel.WARN,
                "service\n", "logger\"", "thread\\", "message", Map.of(), null);

        String json = formatter.format(event);

        assertTrue(json.contains("\"service\":\"service\\n\""));
        assertTrue(json.contains("\"logger\":\"logger\\\"\""));
        assertTrue(json.contains("\"thread\":\"thread\\\\\""));
        assertFalse(json.contains("\n"));
    }

    @Test
    void handlesNullExceptionMessageWithoutTurningNullIntoAString() {
        assertTrue(formatter.format(event("failure", Map.of(),
                new ExceptionDetails("Failure", null)))
                .endsWith("\"exception\":{\"type\":\"Failure\",\"message\":null}}"));
    }

    @Test
    void preservesValidUnicodeAndReplacesUnpairedSurrogates() {
        String emoji = new String(Character.toChars(0x1F600));
        String message = "café " + emoji + (char) 0xD800 + "!"
                + (char) 0xDC00 + (char) 0x2028 + (char) 0x2029 + (char) 0x85;

        String json = formatter.format(event(message, Map.of(), null));

        assertTrue(json.contains("\"message\":\"café " + emoji
                + "\\ufffd!\\ufffd\\u2028\\u2029\\u0085\""));
    }

    private static LogEvent event(String message, Map<String, String> context, ExceptionDetails exception) {
        return new LogEvent(Instant.EPOCH, LogLevel.INFO, "policy-service",
                "PolicyService", "main", message, context, exception);
    }
}
