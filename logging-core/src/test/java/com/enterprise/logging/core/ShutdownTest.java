package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.AppenderMetrics;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ShutdownTest {
    private static final LoggingConfiguration CONFIG =
            new LoggingConfiguration("policy-service", LogLevel.INFO);

    @Test
    void gracefulShutdownDrainsAndReturnsStableDeliveryAndDestinationMetrics() {
        ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG, List.of(events::add));
        try (runtime) {
            Logger logger = runtime.getLogger("PolicyService");
            for (int i = 0; i < 5; i++) {
                logger.info("event-" + i);
            }
            ShutdownResult result = runtime.shutdown(Duration.ofSeconds(3));
            assertTrue(result.completedSuccessfully());
            assertTrue(result.terminated());
            assertFalse(result.timedOut());
            assertEquals(5, events.size());
            assertEquals(0, result.abandonedCount());
            assertEquals(0, result.inFlightCount());
            assertEquals(5, runtime.getAsyncQueueMetrics().successfulDispatchCount());
            assertEquals(List.of(new AppenderMetrics(0, 5, 5, 0, 1, 0)),
                    runtime.getAppenderMetrics());
            assertThrows(UnsupportedOperationException.class, () -> runtime.getAppenderMetrics().clear());
            assertAccounting(runtime);
        }
    }

    @Test
    void deadlineAbandonsOnlyPendingEventsReturnsWhileWriteIsBlockedAndClosesLater() throws Exception {
        GateAppender blocked = new GateAppender(false);
        LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG, List.of(blocked),
                AsyncLoggingConfiguration.dropNew(4));
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Logger logger = runtime.getLogger("PolicyService");
            logger.info("in-flight");
            assertTrue(blocked.entered.await(5, TimeUnit.SECONDS));
            logger.info("queued-1");
            logger.info("queued-2");

            Future<ShutdownResult> stopping = caller.submit(() -> runtime.shutdown(Duration.ofMillis(50)));
            ShutdownResult result = stopping.get(5, TimeUnit.SECONDS);
            assertTrue(result.timedOut());
            assertTrue(runtime.isClosed());
            assertEquals(2, result.abandonedCount());
            assertEquals(1, result.inFlightCount());
            assertEquals(0, blocked.closes.get());
            assertEquals(0, runtime.getAsyncQueueMetrics().queueDepth());
            logger.info("late");
            assertEquals(1, runtime.getRejectedAfterCloseCount());
            assertThrows(IllegalStateException.class, () -> runtime.getLogger("Other"));
            assertAccounting(runtime);

            // Another timed attempt cannot count the same abandoned records twice.
            assertEquals(2, runtime.shutdown(Duration.ZERO).abandonedCount());
            blocked.release.countDown();
            ShutdownResult eventual = runtime.shutdown(Duration.ofSeconds(5));
            assertTrue(eventual.terminated());
            assertFalse(eventual.completedSuccessfully());
            assertEquals(2, eventual.abandonedCount());
            assertEquals(0, eventual.inFlightCount());
            assertEquals(List.of("in-flight"), blocked.messages.stream().toList());
            assertEquals(1, blocked.closes.get());
            assertAccounting(runtime);
        } finally {
            blocked.release.countDown();
            caller.shutdownNow();
            runtime.shutdown(Duration.ofSeconds(5));
        }
    }

    @Test
    void synchronousShutdownDoesNotInterruptBusinessThreadOrCloseItsInFlightDestination() throws Exception {
        GateAppender blocked = new GateAppender(false);
        LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(blocked));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Logger logger = runtime.getLogger("PolicyService");
            Future<?> writing = pool.submit(() -> logger.info("in-flight"));
            assertTrue(blocked.entered.await(5, TimeUnit.SECONDS));
            ShutdownResult result = pool.submit(() -> runtime.shutdown(Duration.ofMillis(50)))
                    .get(5, TimeUnit.SECONDS);
            assertTrue(result.timedOut());
            assertEquals(1, result.inFlightCount());
            assertEquals(0, result.abandonedCount());
            assertEquals(0, blocked.closes.get());
            assertFalse(writing.isDone());

            // Late logging returns even while the resource closer waits.
            pool.submit(() -> logger.info("late")).get(5, TimeUnit.SECONDS);
            assertEquals(1, runtime.getRejectedAfterCloseCount());
            blocked.release.countDown();
            writing.get(5, TimeUnit.SECONDS);
            assertTrue(runtime.shutdown(Duration.ofSeconds(5)).completedSuccessfully());
            assertEquals(1, blocked.closes.get());
            assertEquals(List.of("in-flight"), blocked.messages.stream().toList());
        } finally {
            blocked.release.countDown();
            pool.shutdownNow();
            runtime.shutdown(Duration.ofSeconds(5));
        }
    }

    @Test
    void timeoutAlsoBoundsStalledResourceCloseInBothModes() throws Exception {
        for (boolean async : List.of(false, true)) {
            CountDownLatch closing = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger closes = new AtomicInteger();
            Appender sink = new Appender() {
                @Override public void append(LogEvent event) {}
                @Override public void close() {
                    closes.incrementAndGet();
                    closing.countDown();
                    await(release);
                }
            };
            LoggingRuntime runtime = async
                    ? LoggingRuntime.asynchronous(CONFIG, List.of(sink))
                    : new LoggingRuntime(CONFIG, List.of(sink));
            try {
                Logger logger = runtime.getLogger("PolicyService");
                runtime.shutdown(Duration.ZERO);
                assertTrue(closing.await(5, TimeUnit.SECONDS));
                ShutdownResult outcome = runtime.shutdown(Duration.ofMillis(20));
                assertTrue(outcome.timedOut());
                assertEquals(0, outcome.inFlightCount());
                logger.info("late");
                assertEquals(1, runtime.getRejectedAfterCloseCount());
                release.countDown();
                assertTrue(runtime.shutdown(Duration.ofSeconds(5)).completedSuccessfully());
                assertEquals(1, closes.get());
            } finally {
                release.countDown();
                runtime.shutdown(Duration.ofSeconds(5));
            }
        }
    }

    @Test
    void ordinaryWriteAndCloseFailuresAreIsolatedAndCountedByDestinationWithoutSecretText() {
        AtomicInteger healthyCloses = new AtomicInteger();
        Appender bad = new Appender() {
            @Override public void append(LogEvent event) { throw new IllegalStateException("secret write detail"); }
            @Override public void close() { throw new IllegalStateException("secret close detail"); }
        };
        Appender healthy = new Appender() {
            @Override public void append(LogEvent event) {}
            @Override public void close() { healthyCloses.incrementAndGet(); }
        };
        LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG, List.of(bad, healthy));
        runtime.getLogger("PolicyService").info("first");
        runtime.getLogger("PolicyService").warn("second");
        ShutdownResult outcome = runtime.shutdown(Duration.ofSeconds(5));
        assertTrue(outcome.terminated());
        assertFalse(outcome.completedSuccessfully());
        assertEquals(2, outcome.appenderFailureCount());
        assertEquals(1, outcome.closeFailureCount());
        assertEquals(1, healthyCloses.get());
        assertEquals(2, runtime.getDispatchFailureCount());
        assertEquals(List.of(new AppenderMetrics(0, 2, 0, 2, 1, 1),
                new AppenderMetrics(1, 2, 2, 0, 1, 0)), runtime.getAppenderMetrics());
        assertFalse(outcome.toString().contains("secret"));
        assertAccounting(runtime);
        IllegalStateException error = assertThrows(IllegalStateException.class, runtime::close);
        assertEquals("One or more appenders failed to close", error.getMessage());
        assertNull(error.getCause());
        assertDoesNotThrow(runtime::close);
    }

    @Test
    void fatalWorkerErrorStopsAdmissionCountsFailedInFlightAndAbandonedQueue() throws Exception {
        GateAppender fatal = new GateAppender(true);
        LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG, List.of(fatal),
                AsyncLoggingConfiguration.dropNew(4));
        try {
            Logger logger = runtime.getLogger("PolicyService");
            logger.info("fatal");
            assertTrue(fatal.entered.await(5, TimeUnit.SECONDS));
            logger.info("queued-1");
            logger.info("queued-2");
            fatal.release.countDown();

            ShutdownResult outcome = runtime.shutdown(Duration.ofSeconds(5));
            assertTrue(outcome.terminated());
            assertTrue(outcome.fatalBackgroundFailure());
            assertFalse(outcome.completedSuccessfully());
            assertEquals(2, outcome.abandonedCount());
            assertEquals(1, runtime.getDispatchFailureCount());
            assertEquals(1, outcome.appenderFailureCount());
            assertEquals(1, fatal.closes.get());
            assertEquals(0, outcome.inFlightCount());
            assertAccounting(runtime);
            IllegalStateException error = assertThrows(IllegalStateException.class, runtime::close);
            assertEquals("Logging background worker failed", error.getMessage());
            assertNull(error.getCause());
            assertDoesNotThrow(runtime::close);
        } finally {
            fatal.release.countDown();
            runtime.shutdown(Duration.ofSeconds(5));
        }
    }

    @Test
    void recursiveAppenderCallsDoNotCreateUnboundedLogLoop() {
        for (boolean async : List.of(false, true)) {
            AtomicReference<Logger> ref = new AtomicReference<>();
            AtomicInteger healthy = new AtomicInteger();
            Appender recursive = event -> ref.get().info("recursive");
            Appender mirror = event -> healthy.incrementAndGet();
            try (LoggingRuntime runtime = async
                    ? LoggingRuntime.asynchronous(CONFIG, List.of(recursive, mirror))
                    : new LoggingRuntime(CONFIG, List.of(recursive, mirror))) {
                ref.set(runtime.getLogger("PolicyService"));
                ref.get().info("first");
                assertTrue(runtime.shutdown(Duration.ofSeconds(5)).terminated());
                assertEquals(1, healthy.get());
                assertEquals(1, runtime.getAppenderMetrics().get(0).appendAttempts());
                if (async) {
                    assertEquals(1, runtime.getEnqueuedCount());
                    assertEquals(1, runtime.getDispatchFailureCount());
                }
            }
        }
    }

    @Test
    void invalidDeadlineDoesNotStopRuntimeAndCallerInterruptIsPreserved() {
        try (LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG, List.of(event -> {}))) {
            assertThrows(NullPointerException.class, () -> runtime.shutdown(null));
            assertThrows(IllegalArgumentException.class, () -> runtime.shutdown(Duration.ofNanos(-1)));
            assertThrows(IllegalArgumentException.class, () -> runtime.shutdown(Duration.ofSeconds(Long.MAX_VALUE)));
            assertFalse(runtime.isClosed());
            runtime.getLogger("PolicyService").info("accepted");
            Thread.currentThread().interrupt();
            try {
                assertTrue(runtime.shutdown(Duration.ofSeconds(5)).completedSuccessfully());
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void concurrentShutdownCallsCloseDestinationsOnlyOnce() throws Exception {
        AtomicInteger closes = new AtomicInteger();
        Appender sink = new Appender() {
            @Override public void append(LogEvent event) {}
            @Override public void close() { closes.incrementAndGet(); }
        };
        LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(sink));
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            List<Future<ShutdownResult>> results = java.util.stream.IntStream.range(0, 8)
                    .mapToObj(i -> callers.submit(() -> runtime.shutdown(Duration.ofSeconds(5)))).toList();
            for (Future<ShutdownResult> result : results) {
                assertTrue(result.get(5, TimeUnit.SECONDS).completedSuccessfully());
            }
            assertEquals(1, closes.get());
        } finally {
            callers.shutdownNow();
            runtime.shutdown(Duration.ofSeconds(5));
        }
    }

    private static void assertAccounting(LoggingRuntime runtime) {
        AsyncQueueMetrics m = runtime.getAsyncQueueMetrics();
        assertEquals(m.enqueuedCount(), m.successfulDispatchCount() + m.dispatchFailureCount()
                + m.abandonedCount() + m.queueDepth() + m.inFlightCount());
    }

    private static void await(CountDownLatch release) {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test gate timed out");
            }
        } catch (InterruptedException interruption) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interruption);
        }
    }

    private static final class GateAppender implements Appender {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger closes = new AtomicInteger();
        final ConcurrentLinkedQueue<String> messages = new ConcurrentLinkedQueue<>();
        private final boolean fatal;

        GateAppender(boolean fatal) {
            this.fatal = fatal;
        }

        @Override public void append(LogEvent event) {
            entered.countDown();
            await(release);
            if (fatal) {
                throw new AssertionError("synthetic fatal detail must not become a diagnostic");
            }
            messages.add(event.message());
        }

        @Override public void close() {
            closes.incrementAndGet();
        }
    }
}
