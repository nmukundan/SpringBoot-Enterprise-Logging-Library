package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class BackpressureTest {

    private static final LoggingConfiguration CONFIG =
            new LoggingConfiguration("policy-service", LogLevel.TRACE);

    @Test
    void defaultConfigurationPreservesTenThousandDropNewBehavior() {
        AsyncLoggingConfiguration defaults = AsyncLoggingConfiguration.defaults();
        assertEquals(10_000, defaults.queueCapacity());
        assertEquals(OverflowPolicy.DROP_NEW, defaults.overflowPolicy());
        assertEquals(Duration.ZERO, defaults.maxWait());

        try (LoggingRuntime async = LoggingRuntime.asynchronous(CONFIG, List.of(event -> {}));
             LoggingRuntime sync = new LoggingRuntime(CONFIG, List.of(event -> {}))) {
            assertEquals(10_000, async.getAsyncQueueMetrics().queueCapacity());
            assertEquals(10_000, async.getAsyncQueueMetrics().remainingCapacity());
            assertEquals(0, sync.getAsyncQueueMetrics().queueCapacity());
            assertEquals(0.0, sync.getAsyncQueueMetrics().utilization());
        }
    }

    @Test
    void validatesCapacityPolicyAndTimeoutBeforeStartingWorker() {
        assertThrows(IllegalArgumentException.class, () -> AsyncLoggingConfiguration.dropNew(0));
        assertThrows(NullPointerException.class,
                () -> new AsyncLoggingConfiguration(1, null, Duration.ZERO));
        assertThrows(NullPointerException.class,
                () -> new AsyncLoggingConfiguration(1, OverflowPolicy.DROP_NEW, null));
        assertThrows(IllegalArgumentException.class,
                () -> new AsyncLoggingConfiguration(1, OverflowPolicy.DROP_NEW, Duration.ofMillis(1)));
        assertThrows(IllegalArgumentException.class,
                () -> new AsyncLoggingConfiguration(1, OverflowPolicy.BLOCK_WITH_TIMEOUT, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new AsyncLoggingConfiguration(1, OverflowPolicy.WAIT_FOR_WARN_ERROR, Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class,
                () -> new AsyncLoggingConfiguration(1, OverflowPolicy.BLOCK_WITH_TIMEOUT,
                        Duration.ofSeconds(Long.MAX_VALUE)));
        assertThrows(NullPointerException.class,
                () -> LoggingRuntime.asynchronous(CONFIG, List.of(event -> {}), null));
    }

    @Test
    void dropNewReportsExactDepthPeakCapacityAndOverflowCounters() throws Exception {
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = runtime(2, OverflowPolicy.DROP_NEW, Duration.ZERO, sink);
        try {
            Logger logger = fill(runtime, sink, 2);
            logger.error("drop-even-error");

            AsyncQueueMetrics full = runtime.getAsyncQueueMetrics();
            assertEquals(2, full.queueCapacity());
            assertEquals(2, full.queueDepth());
            assertEquals(2, full.highWaterMark());
            assertEquals(0, full.remainingCapacity());
            assertEquals(1.0, full.utilization());
            assertEquals(3, full.enqueuedCount());
            assertEquals(1, full.fullQueueEncounterCount());
            assertEquals(1, full.droppedFullCount());
            assertEquals(0, full.timedOutCount());
            assertEquals(0, full.waitingProducers());
        } finally {
            sink.release.countDown();
            runtime.close();
        }

        assertEquals(List.of("in-flight", "queued-0", "queued-1"), sink.messages());
        AsyncQueueMetrics drained = runtime.getAsyncQueueMetrics();
        assertEquals(0, drained.queueDepth());
        assertEquals(2, drained.highWaterMark());
        assertEquals(2, drained.remainingCapacity());
        assertEquals(0.0, drained.utilization());
    }

    @Test
    void blockingPolicyAdmitsWaitingProducerWhenConsumerReleasesSpace() throws Exception {
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = runtime(1, OverflowPolicy.BLOCK_WITH_TIMEOUT, Duration.ofSeconds(10), sink);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Logger logger = fill(runtime, sink, 1);
            Future<?> waiting = pool.submit(() -> logger.info("waiting"));
            await(() -> runtime.getAsyncQueueMetrics().waitingProducers() == 1);
            assertFalse(waiting.isDone());
            assertEquals(1, runtime.getAsyncQueueMetrics().queueDepth());

            sink.release.countDown();
            waiting.get(5, TimeUnit.SECONDS);
        } finally {
            sink.release.countDown();
            pool.shutdownNow();
            runtime.close();
        }

        assertEquals(List.of("in-flight", "queued-0", "waiting"), sink.messages());
        AsyncQueueMetrics result = runtime.getAsyncQueueMetrics();
        assertEquals(3, result.enqueuedCount());
        assertEquals(1, result.fullQueueEncounterCount());
        assertEquals(0, result.droppedFullCount());
        assertEquals(0, result.waitingProducers());
    }

    @Test
    void blockingPolicyTimesOutWithoutPerformingProducerIo() throws Exception {
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = runtime(1, OverflowPolicy.BLOCK_WITH_TIMEOUT, Duration.ofMillis(100), sink);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Logger logger = fill(runtime, sink, 1);
            // Never release the consumer until the producer has actually returned.
            pool.submit(() -> logger.info("timed out")).get(5, TimeUnit.SECONDS);

            AsyncQueueMetrics metrics = runtime.getAsyncQueueMetrics();
            assertEquals(2, metrics.enqueuedCount());
            assertEquals(1, metrics.fullQueueEncounterCount());
            assertEquals(1, metrics.timedOutCount());
            assertEquals(1, metrics.droppedFullCount());
            assertEquals(0, metrics.waitingProducers());
            assertTrue(sink.events.isEmpty());
        } finally {
            sink.release.countDown();
            pool.shutdownNow();
            runtime.close();
        }
        assertEquals(List.of("in-flight", "queued-0"), sink.messages());
    }

    @Test
    void severityAwarePolicyDropsLowLevelsButWaitsForWarnAndError() throws Exception {
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = runtime(1, OverflowPolicy.WAIT_FOR_WARN_ERROR, Duration.ofSeconds(10), sink);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Logger logger = fill(runtime, sink, 1);
            // Both tasks must return without the blocked consumer being released.
            pool.submit(() -> {
                logger.trace("drop-trace");
                logger.debug("drop-debug");
                logger.info("drop-info");
            }).get(5, TimeUnit.SECONDS);

            Future<?> warn = pool.submit(() -> logger.warn("keep-warn"));
            Future<?> error = pool.submit(() -> logger.error("keep-error"));
            await(() -> runtime.getAsyncQueueMetrics().waitingProducers() == 2);
            assertEquals(3, runtime.getDroppedFullCount());

            sink.release.countDown();
            warn.get(5, TimeUnit.SECONDS);
            error.get(5, TimeUnit.SECONDS);
        } finally {
            sink.release.countDown();
            pool.shutdownNow();
            runtime.close();
        }

        assertEquals(4, sink.messages().size());
        assertEquals(Set.of("in-flight", "queued-0", "keep-warn", "keep-error"),
                Set.copyOf(sink.messages()));
        AsyncQueueMetrics metrics = runtime.getAsyncQueueMetrics();
        assertEquals(4, metrics.enqueuedCount());
        assertEquals(5, metrics.fullQueueEncounterCount());
        assertEquals(3, metrics.droppedFullCount());
        assertEquals(0, metrics.timedOutCount());
    }

    @Test
    void severityAwarePolicyMayStillDropErrorWhenWaitExpires() throws Exception {
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = runtime(1, OverflowPolicy.WAIT_FOR_WARN_ERROR, Duration.ofMillis(100), sink);
        try {
            Logger logger = fill(runtime, sink, 1);
            logger.error("timed-out-error");
            assertEquals(1, runtime.getAsyncQueueMetrics().timedOutCount());
            assertEquals(1, runtime.getDroppedFullCount());
        } finally {
            sink.release.countDown();
            runtime.close();
        }
        assertEquals(2, sink.messages().size());
    }

    @Test
    void interruptedWaitingProducerIsCountedSeparatelyAndKeepsInterruptStatus() throws Exception {
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = runtime(1, OverflowPolicy.BLOCK_WITH_TIMEOUT, Duration.ofSeconds(10), sink);
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread producer = null;
        try {
            Logger logger = fill(runtime, sink, 1);
            producer = new Thread(() -> {
                logger.info("interrupted");
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            producer.setDaemon(true);
            producer.start();

            await(() -> runtime.getAsyncQueueMetrics().waitingProducers() == 1);
            producer.interrupt();
            producer.join(5_000);

            assertFalse(producer.isAlive());
            assertTrue(interrupted.get());
            AsyncQueueMetrics metrics = runtime.getAsyncQueueMetrics();
            assertEquals(1, metrics.interruptedCount());
            assertEquals(0, metrics.droppedFullCount());
            assertEquals(0, metrics.timedOutCount());
            assertEquals(0, metrics.waitingProducers());
        } finally {
            sink.release.countDown();
            if (producer != null) {
                producer.interrupt();
            }
            runtime.close();
        }
        assertEquals(2, sink.messages().size());
    }

    @Test
    void closureWakesWaitingProducersWithoutAllowingEnqueueAfterStop() throws Exception {
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = runtime(1, OverflowPolicy.BLOCK_WITH_TIMEOUT, Duration.ofSeconds(30), sink);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Logger logger = fill(runtime, sink, 1);
            Future<?> waiting = pool.submit(() -> logger.info("waiting-during-close"));
            await(() -> runtime.getAsyncQueueMetrics().waitingProducers() == 1);

            Future<?> closing = pool.submit(runtime::close);
            waiting.get(5, TimeUnit.SECONDS);
            assertFalse(closing.isDone(), "consumer is still gated");
            assertTrue(runtime.isClosed());
            assertEquals(1, runtime.getRejectedAfterCloseCount());
            assertEquals(0, runtime.getAsyncQueueMetrics().waitingProducers());

            sink.release.countDown();
            closing.get(5, TimeUnit.SECONDS);
        } finally {
            sink.release.countDown();
            pool.shutdownNow();
            runtime.close();
        }
        assertEquals(List.of("in-flight", "queued-0"), sink.messages());
        assertEquals(2, runtime.getEnqueuedCount());
        assertEquals(0, runtime.getAsyncQueueMetrics().timedOutCount());
    }

    @Test
    void fourWaitingProducersRecoverWithoutLossOrExceedingQueueCapacity() throws Exception {
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = runtime(1, OverflowPolicy.BLOCK_WITH_TIMEOUT, Duration.ofSeconds(10), sink);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Logger logger = fill(runtime, sink, 1);
            List<Future<?>> producers = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String message = "producer-" + i;
                producers.add(pool.submit(() -> logger.info(message)));
            }
            await(() -> runtime.getAsyncQueueMetrics().waitingProducers() == 4);
            sink.release.countDown();
            for (Future<?> producer : producers) {
                producer.get(5, TimeUnit.SECONDS);
            }
        } finally {
            sink.release.countDown();
            pool.shutdownNow();
            runtime.close();
        }

        assertEquals(6, sink.messages().size());
        assertEquals(Set.of("in-flight", "queued-0", "producer-0", "producer-1",
                "producer-2", "producer-3"), Set.copyOf(sink.messages()));
        AsyncQueueMetrics metrics = runtime.getAsyncQueueMetrics();
        assertEquals(6, metrics.enqueuedCount());
        assertEquals(4, metrics.fullQueueEncounterCount());
        assertEquals(1, metrics.highWaterMark());
        assertEquals(0, metrics.droppedFullCount());
        assertEquals(0, metrics.waitingProducers());
    }

    private static LoggingRuntime runtime(int capacity, OverflowPolicy policy,
                                          Duration wait, Appender appender) {
        return LoggingRuntime.asynchronous(CONFIG, List.of(appender),
                new AsyncLoggingConfiguration(capacity, policy, wait));
    }

    private static Logger fill(LoggingRuntime runtime, GateAppender sink, int capacity)
            throws InterruptedException {
        Logger logger = runtime.getLogger("PolicyService");
        logger.info("in-flight");
        assertTrue(sink.entered.await(5, TimeUnit.SECONDS));
        for (int i = 0; i < capacity; i++) {
            logger.info("queued-" + i);
        }
        assertEquals(capacity, runtime.getAsyncQueueMetrics().queueDepth());
        return logger;
    }

    private static void await(BooleanSupplier predicate) throws InterruptedException {
        long start = System.nanoTime();
        while (!predicate.getAsBoolean()) {
            if (System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(5)) {
                fail("Timed out waiting for expected producer state");
            }
            Thread.sleep(2);
        }
    }

    private static final class GateAppender implements Appender {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();

        @Override
        public void append(LogEvent event) {
            entered.countDown();
            try {
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test gate was not released");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
            events.add(event);
        }

        List<String> messages() {
            return events.stream().map(LogEvent::message).collect(Collectors.toList());
        }
    }
}
