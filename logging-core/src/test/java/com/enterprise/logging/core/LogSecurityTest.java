package com.enterprise.logging.core;

import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.ExceptionDetails;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.core.formatter.JsonFormatter;
import com.enterprise.logging.core.formatter.PlainTextFormatter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.*;

class LogSecurityTest {
    private static final LoggingConfiguration DEFAULT =
            new LoggingConfiguration("policy-service", LogLevel.INFO);

    @Test
    void masksKnownPatternsIncludingQuotedValuesAndCredentials() {
        List<LogEvent> events = new ArrayList<>();
        try (LoggingRuntime runtime = new LoggingRuntime(DEFAULT, List.of(events::add))) {
            runtime.getLogger("PolicyService").info(
                    "password=demoPass apiKey=\"demo key\" token='sample token' Bearer fakeBearer "
                            + "ssn: 123-45-6789");
            runtime.getLogger("PolicyService").info("Authorization: Basic fakeBasic");
            runtime.getLogger("PolicyService").info("{\"password\":\"foo\\\"bar\",\"ok\":true}");
            runtime.getLogger("PolicyService").info("Cookie: session=fakeSession; other=fakeOther");
        }
        String output = events.toString();
        for (String secret : List.of("demoPass", "demo key", "sample token", "fakeBearer",
                "123-45-6789", "fakeBasic", "foo\\\"bar", "fakeSession", "fakeOther")) {
            assertFalse(output.contains(secret));
        }
        assertTrue(events.get(0).message().contains("password=[REDACTED]"));
        assertTrue(events.get(2).message().contains("\"ok\":true"));
    }

    @Test
    void allowlistsMdcAndSanitizesValuesWithoutMutatingThreadContext() {
        List<LogEvent> events = new ArrayList<>();
        try (LoggingRuntime runtime = new LoggingRuntime(DEFAULT, List.of(events::add));
             CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                     "requestId", "REQ-1", "correlationId", "CORR-1",
                     "traceId", "token=demoSecret", "password", "private-value",
                     "customerName", "private-name"))) {
            runtime.getLogger("PolicyService").info("created");
            assertEquals("token=demoSecret", CustomMDC.get("traceId"));
            assertEquals("private-value", CustomMDC.get("password"));
        }
        assertEquals(Map.of("requestId", "REQ-1", "correlationId", "CORR-1",
                "traceId", "token=[REDACTED]"), events.get(0).context());
    }

    @Test
    void supportsCustomSafeAllowlistAndRejectsUnsafeConfiguration() {
        Set<String> keys = new HashSet<>(Set.of("tenantId"));
        LogSecurityConfiguration policy = new LogSecurityConfiguration(keys, 80, 40, 80, 4, 2);
        keys.add("requestId");
        assertEquals(Set.of("tenantId"), policy.allowedMdcKeys());
        assertThrows(UnsupportedOperationException.class, () -> policy.allowedMdcKeys().add("newKey"));
        assertThrows(IllegalArgumentException.class,
                () -> new LogSecurityConfiguration(Set.of("api_key"), 80, 40, 80, 4, 2));
        assertThrows(IllegalArgumentException.class,
                () -> new LogSecurityConfiguration(Set.of("requestId"), 0, 40, 80, 4, 2));
        assertThrows(IllegalArgumentException.class,
                () -> new LogSecurityConfiguration(Set.of(), 8193, 40, 80, 4, 2));
        assertThrows(IllegalArgumentException.class,
                () -> new LogSecurityConfiguration(Set.of(), 20, 40, 80, 4, 9));

        List<LogEvent> events = new ArrayList<>();
        try (LoggingRuntime runtime = new LoggingRuntime(
                new LoggingConfiguration("policy-service", LogLevel.INFO, policy), List.of(events::add));
             CustomMDC.Scope ignored = CustomMDC.withContext(Map.of("tenantId", "T-1", "requestId", "REQ-1"))) {
            runtime.getLogger("PolicyService").info("created");
        }
        assertEquals(Map.of("tenantId", "T-1"), events.get(0).context());
    }

    @Test
    void replacesOversizedFieldsInsteadOfLeakingPrefixesAndBoundsReplacement() {
        LogSecurityConfiguration policy = new LogSecurityConfiguration(Set.of("requestId"), 16, 3, 16, 4, 2);
        List<LogEvent> events = new ArrayList<>();
        try (LoggingRuntime runtime = new LoggingRuntime(
                new LoggingConfiguration("s".repeat(300), LogLevel.INFO, policy), List.of(events::add));
             CustomMDC.Scope ignored = CustomMDC.withValue("requestId", "original-secret")) {
            runtime.getLogger("l".repeat(300)).error("password=superlongsecret",
                    new IllegalArgumentException("password=superlongsecret"));
        }
        LogEvent event = events.get(0);
        assertEquals("[OVERSIZE]", event.message());
        assertEquals("[OVERSIZE]", event.serviceName());
        assertEquals("[OVERSIZE]", event.loggerName());
        assertEquals("[OVERSIZE]", event.exception().message());
        assertEquals("***", event.context().get("requestId"));
        assertEquals("[OVERSIZE]", SensitiveDataMasker.sanitize("password=x", 10));
        assertFalse(event.toString().contains("superlongsecret"));
    }

    @Test
    void capturesImmutableStackCauseAndSuppressedDetailsAndMasksEveryNode() {
        List<LogEvent> events = new ArrayList<>();
        IllegalArgumentException cause = new IllegalArgumentException("token=causeSecret");
        IllegalStateException failure = new IllegalStateException("password=topSecret", cause);
        failure.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("PolicyService", "create", "PolicyService.java", 42)});
        failure.addSuppressed(new RuntimeException("api_key=suppressedSecret"));
        try (LoggingRuntime runtime = new LoggingRuntime(DEFAULT, List.of(events::add))) {
            runtime.getLogger("PolicyService").error("failed", failure);
        }
        failure.setStackTrace(new StackTraceElement[0]);
        failure.addSuppressed(new RuntimeException("added later"));

        ExceptionDetails detail = events.get(0).exception();
        assertEquals(List.of("PolicyService.create(PolicyService.java:42)"), detail.stackTrace());
        assertEquals("password=[REDACTED]", detail.message());
        assertEquals("token=[REDACTED]", detail.cause().message());
        assertEquals("api_key=[REDACTED]", detail.suppressed().get(0).message());
        assertEquals(1, detail.suppressed().size());
        assertThrows(UnsupportedOperationException.class, () -> detail.stackTrace().clear());
        assertThrows(UnsupportedOperationException.class, () -> detail.suppressed().clear());
    }

    @Test
    void boundsFrameAndTotalExceptionNodeCountAndHandlesCycles() {
        LogSecurityConfiguration policy = new LogSecurityConfiguration(Set.of(), 100, 100, 100, 1, 2);
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second");
        first.initCause(second);
        second.initCause(first);
        first.addSuppressed(new RuntimeException("omitted"));
        first.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("A", "a", "A.java", 1),
                new StackTraceElement("B", "b", "B.java", 2)});

        ExceptionDetails detail = ExceptionSnapshot.capture(first, policy);
        assertEquals(1, detail.stackTrace().size());
        assertTrue(detail.truncated());
        assertNotNull(detail.cause());
        assertTrue(detail.cause().truncated());
        assertNull(detail.cause().cause());
        assertTrue(detail.suppressed().isEmpty());

        ExceptionDetails withBudget = ExceptionSnapshot.capture(first, LogSecurityConfiguration.defaults());
        assertTrue(withBudget.cause().truncated());
        assertNull(withBudget.cause().cause());
    }

    @Test
    void safelyHandlesThrowingExceptionAccessor() {
        RuntimeException malformed = new RuntimeException() {
            @Override
            public String getMessage() {
                throw new IllegalStateException("password=accessorSecret");
            }
        };
        ExceptionDetails detail = ExceptionSnapshot.capture(malformed, LogSecurityConfiguration.defaults());
        assertTrue(detail.truncated());
        assertNull(detail.message());
        assertFalse(detail.toString().contains("accessorSecret"));
    }

    @Test
    void asyncDeliveryUsesSamePolicyAndProducerSnapshotBeforeEnqueue() {
        ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        RuntimeException failure = new RuntimeException("password=demoPassword");
        failure.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("Worker", "run", "Worker.java", 1)});
        try (LoggingRuntime runtime = LoggingRuntime.asynchronous(DEFAULT, List.of(events::add));
             CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                     "requestId", "REQ-1", "password", "hiddenContext"))) {
            runtime.getLogger("PolicyService").error("token=asyncSecret", failure);
            CustomMDC.put("requestId", "REQ-2");
            failure.setStackTrace(new StackTraceElement[0]);
        }
        LogEvent event = events.remove();
        assertEquals(Map.of("requestId", "REQ-1"), event.context());
        assertEquals("token=[REDACTED]", event.message());
        assertEquals("password=[REDACTED]", event.exception().message());
        assertEquals(List.of("Worker.run(Worker.java:1)"), event.exception().stackTrace());
    }

    @Test
    void bothFormattersEscapeExtendedExceptionFieldsAndExposeTruncation() {
        ExceptionDetails detail = new ExceptionDetails("Failure", "bad\nline",
                List.of("frame\none"), new ExceptionDetails("Cause", null),
                List.of(new ExceptionDetails("Suppressed", "more")), true);
        LogEvent event = new LogEvent(java.time.Instant.EPOCH, LogLevel.ERROR,
                "service", "logger", "main", "failed", Map.of(), detail);
        for (String output : List.of(new JsonFormatter().format(event), new PlainTextFormatter().format(event))) {
            assertTrue(output.contains("\"stackTrace\":[\"frame\\none\"]"));
            assertTrue(output.contains("\"cause\":{\"type\":\"Cause\",\"message\":null}"));
            assertTrue(output.contains("\"suppressed\":[{\"type\":\"Suppressed\",\"message\":\"more\"}]"));
            assertTrue(output.contains("\"truncated\":true"));
            assertFalse(output.contains("\n"));
        }
    }
}
