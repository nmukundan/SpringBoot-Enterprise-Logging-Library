package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.formatter.JsonFormatter;
import com.enterprise.logging.core.formatter.PlainTextFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class MdcLoggingTest {

    @BeforeEach
    void beforeTest() {
        CustomMDC.clear();
    }

    @AfterEach
    void afterTest() {
        CustomMDC.clear();
    }

    @Test
    void capturesImmutableContextAtEachLogCallAndDoesNotReadLaterChanges() {
        List<LogEvent> events = new ArrayList<>();
        Logger logger = new SynchronousLogger("policy-service", "PolicyService",
                LogLevel.INFO, events::add);

        CustomMDC.put("requestId", "REQ-1");
        logger.info("first");
        CustomMDC.put("requestId", "REQ-2");
        logger.info("second");
        CustomMDC.clear();
        logger.info("outside request");

        assertEquals(Map.of("requestId", "REQ-1"), events.get(0).context());
        assertEquals(Map.of("requestId", "REQ-2"), events.get(1).context());
        assertEquals(Map.of(), events.get(2).context());
        assertThrows(UnsupportedOperationException.class,
                () -> events.get(0).context().put("requestId", "changed"));
    }

    @Test
    void keepsCorrelationAcrossNamedLoggersAndExecutorThreadsWithoutLeaking() throws Exception {
        ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<LogEvent> mirror = new ConcurrentLinkedQueue<>();
        Appender first = events::add;
        Appender second = mirror::add;
        ExecutorService worker = Executors.newSingleThreadExecutor();

        try (LoggingRuntime runtime = new LoggingRuntime(
                new LoggingConfiguration("policy-service", LogLevel.INFO), List.of(first, second))) {
            Logger policy = runtime.getLogger("PolicyService");
            Logger validator = runtime.getLogger("PolicyValidator");

            try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                    "requestId", "REQ-1", "correlationId", "CORR-1"))) {
                policy.info("start");
                worker.submit(CustomMDC.wrap(() -> validator.info("validate"))).get(5, TimeUnit.SECONDS);
            }

            worker.submit(() -> validator.info("background")).get(5, TimeUnit.SECONDS);
            List<LogEvent> written = List.copyOf(events);

            assertEquals(3, written.size());
            assertEquals("PolicyService", written.get(0).loggerName());
            assertEquals("PolicyValidator", written.get(1).loggerName());
            assertEquals("CORR-1", written.get(0).context().get("correlationId"));
            assertEquals(written.get(0).context(), written.get(1).context());
            assertNotEquals(written.get(0).threadName(), written.get(1).threadName());
            assertEquals(written.get(1).threadName(), written.get(2).threadName());
            assertTrue(written.get(2).context().isEmpty());
            assertTrue(CustomMDC.snapshot().isEmpty());
            assertEquals(written, List.copyOf(mirror));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void concurrentRequestsSharingLoggerKeepIndependentRequestIds() throws Exception {
        ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        Logger logger = new SynchronousLogger("policy-service", "PolicyService",
                LogLevel.INFO, events::add);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        int count = 100;

        try {
            List<Callable<Void>> tasks = IntStream.range(0, count)
                    .mapToObj(i -> (Callable<Void>) () -> {
                        assertTrue(CustomMDC.snapshot().isEmpty(), "reused worker leaked context");
                        String id = "REQ-" + i;
                        try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of("requestId", id))) {
                            logger.info(id);
                        }
                        assertTrue(CustomMDC.snapshot().isEmpty());
                        return null;
                    }).toList();
            for (Future<Void> future : pool.invokeAll(tasks, 10, TimeUnit.SECONDS)) {
                future.get();
            }

            Map<String, String> observed = new ConcurrentHashMap<>();
            assertEquals(count, events.size());
            for (LogEvent event : events) {
                assertNull(observed.put(event.message(), event.context().get("requestId")));
                assertEquals(event.message(), event.context().get("requestId"));
            }
            assertEquals(count, observed.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rendersContextInBothFormatsAndLeavesDisabledCallsUndelivered() {
        List<LogEvent> events = new ArrayList<>();
        Logger logger = new SynchronousLogger("policy-service", "PolicyService",
                LogLevel.INFO, events::add);

        try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of("requestId", "REQ-1"))) {
            logger.debug("filtered");
            logger.info("created");

            assertEquals(1, events.size());
            assertEquals("REQ-1", CustomMDC.get("requestId"));
        }

        assertTrue(new JsonFormatter().format(events.get(0)).contains("\"context\":{\"requestId\":\"REQ-1\"}"));
        assertTrue(new PlainTextFormatter().format(events.get(0)).contains("context={\"requestId\":\"REQ-1\"}"));
        assertTrue(CustomMDC.snapshot().isEmpty());
    }
}
