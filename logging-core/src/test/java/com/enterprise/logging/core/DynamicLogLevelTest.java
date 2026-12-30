package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class DynamicLogLevelTest {
    private static final LoggingConfiguration CONFIG =
            new LoggingConfiguration("policy-service", LogLevel.INFO);

    @Test
    void existingAndNewNamedLoggersObserveRuntimeThresholdWithoutRecreation() {
        List<LogEvent> events = new ArrayList<>();
        try (LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(events::add))) {
            Logger logger = runtime.getLogger("Policy");
            assertFalse(logger.isEnabled(LogLevel.DEBUG));
            logger.debug("filtered");
            runtime.setThreshold(LogLevel.DEBUG);
            assertEquals(LogLevel.DEBUG, runtime.getThreshold());
            assertSame(logger, runtime.getLogger("Policy"));
            assertTrue(logger.isEnabled(LogLevel.DEBUG));
            logger.debug("enabled");
            runtime.getLogger("NewLogger").debug("new logger");
            runtime.setThreshold(LogLevel.ERROR);
            logger.warn("filtered again");
            logger.error("error");

            assertEquals(List.of("enabled", "new logger", "error"),
                    events.stream().map(LogEvent::message).toList());
            assertEquals(LogLevel.INFO, CONFIG.threshold());
        }
    }

    @Test
    void exactNamedOverrideTakesPrecedenceAndCanBeCleared() {
        List<LogEvent> events = new ArrayList<>();
        try (LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(events::add))) {
            Logger policy = runtime.getLogger("Policy");
            runtime.setLoggerThreshold("Policy", LogLevel.DEBUG);
            runtime.setLoggerThreshold("Future", LogLevel.TRACE);
            policy.debug("policy");
            runtime.getLogger("Future").trace("future");
            runtime.getLogger("Policy.Child").debug("not inherited");
            runtime.setThreshold(LogLevel.WARN);
            assertEquals(LogLevel.DEBUG, runtime.getEffectiveThreshold("Policy"));
            policy.debug("override");
            runtime.clearLoggerThreshold("Policy");
            runtime.clearLoggerThreshold("unknown");
            assertEquals(LogLevel.WARN, runtime.getEffectiveThreshold("Policy"));
            policy.info("filtered");
            policy.warn("fallback");
            assertEquals(List.of("policy", "future", "override", "fallback"),
                    events.stream().map(LogEvent::message).toList());
        }
    }

    @Test
    void changesAreRuntimeLocalAndStandaloneLoggerRemainsFixed() {
        List<LogEvent> events = new ArrayList<>();
        Logger standalone = new SynchronousLogger("policy", "Policy", LogLevel.INFO, events::add);
        try (LoggingRuntime first = new LoggingRuntime(CONFIG, List.of(events::add));
             LoggingRuntime second = new LoggingRuntime(CONFIG, List.of(events::add))) {
            first.setThreshold(LogLevel.DEBUG);
            assertTrue(first.getLogger("Policy").isEnabled(LogLevel.DEBUG));
            assertFalse(second.getLogger("Policy").isEnabled(LogLevel.DEBUG));
            assertFalse(standalone.isEnabled(LogLevel.DEBUG));
        }
    }

    @Test
    void asyncChangesAffectNewCallsButDoNotRefilterAlreadyQueuedEvents() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ConcurrentLinkedQueue<LogEvent> written = new ConcurrentLinkedQueue<>();
        Appender appender = event -> {
            if (event.message().equals("block")) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for test");
                    }
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure);
                }
            }
            written.add(event);
        };
        LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG, List.of(appender));
        try {
            Logger logger = runtime.getLogger("Policy");
            logger.info("block");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            logger.info("already queued");
            runtime.setThreshold(LogLevel.ERROR);
            logger.info("filtered");
            runtime.setLoggerThreshold("Policy", LogLevel.DEBUG);
            logger.debug("override enabled");
            runtime.clearLoggerThreshold("Policy");
            logger.debug("filtered again");
            assertEquals(3, runtime.getEnqueuedCount());
        } finally {
            release.countDown();
            runtime.close();
        }
        assertEquals(List.of("block", "already queued", "override enabled"),
                written.stream().map(LogEvent::message).toList());
    }

    @Test
    void concurrentControlPlaneUpdatesDoNotLoseUnrelatedOverrides() throws Exception {
        try (LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(event -> {}))) {
            ExecutorService workers = Executors.newFixedThreadPool(4);
            try {
                List<Future<?>> tasks = new ArrayList<>();
                for (int i = 0; i < 100; i++) {
                    String name = "Logger-" + i;
                    tasks.add(workers.submit(() -> runtime.setLoggerThreshold(name, LogLevel.DEBUG)));
                }
                for (Future<?> result : tasks) {
                    result.get(5, TimeUnit.SECONDS);
                }
                for (int i = 0; i < 100; i++) {
                    assertEquals(LogLevel.DEBUG, runtime.getEffectiveThreshold("Logger-" + i));
                }
            } finally {
                workers.shutdownNow();
            }
        }
    }

    @Test
    void rejectsInvalidAdministrativeUpdatesAndUpdatesAfterClose() {
        LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(event -> {}));
        try {
            assertThrows(NullPointerException.class, () -> runtime.setThreshold(null));
            assertThrows(IllegalArgumentException.class, () -> runtime.setLoggerThreshold(" ", LogLevel.DEBUG));
            assertThrows(NullPointerException.class, () -> runtime.setLoggerThreshold("Policy", null));
            assertEquals(LogLevel.INFO, runtime.getThreshold());
        } finally {
            runtime.close();
        }
        assertThrows(IllegalStateException.class, () -> runtime.setThreshold(LogLevel.DEBUG));
        assertThrows(IllegalStateException.class, () -> runtime.setLoggerThreshold("Policy", LogLevel.DEBUG));
        assertThrows(IllegalStateException.class, () -> runtime.clearLoggerThreshold("Policy"));
    }
}
