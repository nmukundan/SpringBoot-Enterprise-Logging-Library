package com.enterprise.logging.core;

import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class SynchronousLoggerTest {

    private static final Instant NOW = Instant.parse("2025-01-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void filtersEveryLevelAgainstEachConfiguredThreshold() {
        for (LogLevel threshold : LogLevel.values()) {
            List<LogEvent> events = new ArrayList<>();
            SynchronousLogger logger = logger(threshold, events);

            for (LogLevel level : LogLevel.values()) {
                boolean expected = level.ordinal() >= threshold.ordinal();
                assertEquals(expected, logger.isEnabled(level));
                logger.log(level, level.name());
            }

            assertEquals(
                    List.of(LogLevel.values()).subList(threshold.ordinal(), LogLevel.values().length),
                    events.stream().map(LogEvent::level).toList());
        }
    }

    @Test
    void capturesProducerMetadataWithDeterministicTimestamp() {
        List<LogEvent> events = new ArrayList<>();
        SynchronousLogger logger = logger(LogLevel.INFO, events);

        logger.info("Policy created");

        assertEquals(1, events.size());
        LogEvent event = events.get(0);
        assertEquals(NOW, event.timestamp());
        assertEquals(LogLevel.INFO, event.level());
        assertEquals("policy-service", event.serviceName());
        assertEquals("PolicyService", event.loggerName());
        assertEquals("PolicyService", logger.getName());
        assertEquals(Thread.currentThread().getName(), event.threadName());
        assertEquals("Policy created", event.message());
        assertEquals(Map.of(), event.context());
        assertNull(event.exception());
    }

    @Test
    void capturesExceptionMetadataWithoutRetainingOriginalThrowable() {
        List<LogEvent> events = new ArrayList<>();
        SynchronousLogger logger = logger(LogLevel.INFO, events);
        IllegalStateException failure = new IllegalStateException("invalid request");

        logger.error("Policy failed", failure);

        failure.setStackTrace(new StackTraceElement[0]);
        assertEquals(1, events.size());
        LogEvent event = events.get(0);
        assertEquals("java.lang.IllegalStateException", event.exception().type());
        assertEquals("invalid request", event.exception().message());
        assertEquals(LogLevel.ERROR, event.level());
    }

    @Test
    void disabledLevelDoesNotCreateAnEventOrReadExceptionMetadata() {
        List<LogEvent> events = new ArrayList<>();
        SynchronousLogger logger = logger(LogLevel.INFO, events);
        RuntimeException failure = new RuntimeException("unused") {
            @Override
            public String getMessage() {
                throw new AssertionError("Disabled logs must not inspect the exception");
            }
        };

        logger.log(LogLevel.DEBUG, "ignored", failure);

        assertTrue(events.isEmpty());
        assertEquals(0, logger.getSinkFailureCount());
    }

    @Test
    void isolatesOrdinarySinkFailuresAndCountsThem() {
        SynchronousLogger logger = new SynchronousLogger("policy-service", "PolicyService",
                LogLevel.INFO, event -> { throw new IllegalStateException("sink unavailable"); }, CLOCK);

        assertDoesNotThrow(() -> logger.info("first"));
        assertDoesNotThrow(() -> logger.error("second"));
        logger.debug("not attempted");

        assertEquals(2, logger.getSinkFailureCount());
    }

    @Test
    void concurrentProducersDoNotLoseOrDuplicateEventsWithThreadSafeSink() throws Exception {
        int count = 200;
        ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        SynchronousLogger logger = new SynchronousLogger("policy-service", "PolicyService",
                LogLevel.INFO, events::add, CLOCK);
        ExecutorService executor = Executors.newFixedThreadPool(4);

        try {
            List<Callable<Void>> tasks = IntStream.range(0, count)
                    .mapToObj(i -> (Callable<Void>) () -> {
                        logger.info("event-" + i);
                        return null;
                    })
                    .toList();

            List<Future<Void>> futures = executor.invokeAll(tasks, 10, TimeUnit.SECONDS);
            for (Future<Void> future : futures) {
                future.get();
            }

            assertEquals(count, events.size());
            assertEquals(count, events.stream().map(LogEvent::message).distinct().count());
            assertTrue(events.stream().allMatch(event -> event.level() == LogLevel.INFO));
            assertEquals(0, logger.getSinkFailureCount());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void validatesConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new SynchronousLogger(
                " ", "PolicyService", LogLevel.INFO, ignored -> {}));
        assertThrows(NullPointerException.class, () -> new SynchronousLogger(
                "policy-service", "PolicyService", null, ignored -> {}));
    }

    private static SynchronousLogger logger(LogLevel threshold, List<LogEvent> events) {
        return new SynchronousLogger("policy-service", "PolicyService", threshold, events::add, CLOCK);
    }
}
