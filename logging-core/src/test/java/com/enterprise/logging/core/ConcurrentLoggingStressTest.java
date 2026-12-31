package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ConcurrentLoggingStressTest {
    private static final LoggingConfiguration CONFIG =
            new LoggingConfiguration("policy-service", LogLevel.INFO);
    private static final int PRODUCERS = 8;

    @Test
    void eightProducersPreserveIdentityMdcMaskingAndPerProducerOrderWithoutLoss() throws Exception {
        int perProducer = 500;
        int total = PRODUCERS * perProducer;
        ConcurrentLinkedQueue<LogEvent> received = new ConcurrentLinkedQueue<>();
        try (LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG, List.of(received::add),
                AsyncLoggingConfiguration.dropNew(total))) {
            Logger logger = runtime.getLogger("Shared");
            runProducers(PRODUCERS, p -> {
                for (int i = 0; i < perProducer; i++) {
                    String id = p + "-" + i;
                    try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                            "requestId", id, "correlationId", "CORR-" + p,
                            "password", "synthetic-context"))) {
                        logger.info("event-" + id + " password=synthetic-value");
                    }
                    assertTrue(CustomMDC.snapshot().isEmpty(), "request leaked into producer");
                }
            });
            assertTrue(runtime.shutdown(Duration.ofSeconds(10)).completedSuccessfully());

            Set<String> unique = new HashSet<>();
            int[] next = new int[PRODUCERS];
            for (LogEvent event : received) {
                String id = event.context().get("requestId");
                assertNotNull(id);
                assertTrue(unique.add(id), "duplicate request " + id);
                String[] parts = id.split("-");
                int producer = Integer.parseInt(parts[0]);
                int sequence = Integer.parseInt(parts[1]);
                assertEquals(next[producer]++, sequence, "per-producer order");
                assertEquals(Map.of("requestId", id, "correlationId", "CORR-" + producer),
                        event.context());
                assertEquals("event-" + id + " password=[REDACTED]", event.message());
            }
            assertEquals(total, unique.size());
            for (int count : next) assertEquals(perProducer, count);
            AsyncQueueMetrics m = runtime.getAsyncQueueMetrics();
            assertEquals(total, m.enqueuedCount());
            assertEquals(total, m.successfulDispatchCount());
            assertEquals(0, m.droppedFullCount());
            assertAccounting(m);
        }
    }

    @Test
    void saturatedDropNewQueueRemainsBoundedAndEveryAttemptIsAccountedFor() throws Exception {
        int capacity = 64;
        int perProducer = 200;
        int attempted = PRODUCERS * perProducer;
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG, List.of(sink),
                AsyncLoggingConfiguration.dropNew(capacity));
        try {
            Logger logger = runtime.getLogger("Shared");
            logger.info("in-flight");
            assertTrue(sink.entered.await(5, TimeUnit.SECONDS));
            runProducers(PRODUCERS, p -> {
                for (int i = 0; i < perProducer; i++) {
                    logger.info("event-" + p + "-" + i);
                }
            });

            // The worker cannot dequeue while the first append is gated.
            AsyncQueueMetrics full = runtime.getAsyncQueueMetrics();
            assertEquals(capacity, full.queueDepth());
            assertEquals(capacity, full.highWaterMark());
            assertEquals(capacity + 1L, full.enqueuedCount());
            assertEquals(attempted - capacity, full.droppedFullCount());
            assertEquals(full.droppedFullCount(), full.fullQueueEncounterCount());
            assertEquals(1, full.inFlightCount());
            assertAccounting(full);
            sink.release.countDown();
            assertTrue(runtime.shutdown(Duration.ofSeconds(10)).completedSuccessfully());

            AsyncQueueMetrics done = runtime.getAsyncQueueMetrics();
            assertEquals(capacity + 1L, done.successfulDispatchCount());
            assertEquals(capacity + 1, sink.messages.size());
            assertEquals(sink.messages.size(), new HashSet<>(sink.messages).size());
            assertAccounting(done);
        } finally {
            sink.release.countDown();
            runtime.shutdown(Duration.ofSeconds(10));
        }
    }

    @Test
    void smallWaitingQueueUnderContentionRetainsAllAcceptedEventsAndReportsTimeoutsSeparately()
            throws Exception {
        int capacity = 4;
        int perProducer = 200;
        int total = PRODUCERS * perProducer;
        ConcurrentLinkedQueue<String> received = new ConcurrentLinkedQueue<>();
        AsyncLoggingConfiguration policy = new AsyncLoggingConfiguration(
                capacity, OverflowPolicy.BLOCK_WITH_TIMEOUT, Duration.ofMillis(100));
        try (LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG,
                List.of(event -> received.add(event.message())), policy)) {
            Logger logger = runtime.getLogger("Shared");
            runProducers(PRODUCERS, p -> {
                for (int i = 0; i < perProducer; i++) {
                    logger.info("event-" + p + "-" + i);
                }
            });
            assertTrue(runtime.shutdown(Duration.ofSeconds(10)).completedSuccessfully());
            AsyncQueueMetrics done = runtime.getAsyncQueueMetrics();

            // Scheduling/GC can cause real timeouts. Check correctness, not a latency SLA.
            assertEquals(total, done.enqueuedCount() + done.droppedFullCount());
            assertEquals(done.droppedFullCount(), done.timedOutCount());
            assertEquals(done.enqueuedCount(), received.size());
            assertEquals(received.size(), new HashSet<>(received).size());
            assertTrue(done.highWaterMark() <= capacity);
            assertEquals(0, done.waitingProducers());
            assertEquals(0, done.interruptedCount());
            assertAccounting(done);
        }
    }

    @Test
    void producersRacingShutdownHaveOnlyAdmissionDropOrRejectionAndNoDoubleCount() throws Exception {
        int capacity = 32;
        int perProducer = 250;
        int total = PRODUCERS * perProducer;
        GateAppender sink = new GateAppender();
        LoggingRuntime runtime = LoggingRuntime.asynchronous(CONFIG, List.of(sink),
                AsyncLoggingConfiguration.dropNew(capacity));
        ExecutorService workers = Executors.newFixedThreadPool(PRODUCERS);
        CountDownLatch ready = new CountDownLatch(PRODUCERS);
        CountDownLatch race = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        try {
            Logger logger = runtime.getLogger("Shared");
            logger.info("in-flight");
            assertTrue(sink.entered.await(5, TimeUnit.SECONDS));
            for (int p = 0; p < PRODUCERS; p++) {
                int producer = p;
                jobs.add(workers.submit(() -> {
                    ready.countDown();
                    await(race);
                    for (int i = 0; i < perProducer; i++) {
                        logger.info("event-" + producer + "-" + i);
                    }
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            race.countDown();
            ShutdownResult result = runtime.shutdown(Duration.ZERO);
            assertTrue(result.timedOut());
            for (Future<?> job : jobs) job.get(10, TimeUnit.SECONDS);
            AsyncQueueMetrics stopped = runtime.getAsyncQueueMetrics();
            assertEquals(total + 1L, stopped.enqueuedCount()
                    + stopped.droppedFullCount() + stopped.rejectedAfterCloseCount());
            assertEquals(stopped.enqueuedCount() - 1, stopped.abandonedCount());
            assertTrue(stopped.highWaterMark() <= capacity);
            assertEquals(0, stopped.queueDepth());
            assertAccounting(stopped);

            sink.release.countDown();
            assertTrue(runtime.shutdown(Duration.ofSeconds(10)).terminated());
            assertEquals(List.of("in-flight"), List.copyOf(sink.messages));
            assertAccounting(runtime.getAsyncQueueMetrics());
        } finally {
            race.countDown();
            sink.release.countDown();
            workers.shutdownNow();
            runtime.shutdown(Duration.ofSeconds(10));
        }
    }

    private static void assertAccounting(AsyncQueueMetrics m) {
        assertEquals(m.enqueuedCount(), m.successfulDispatchCount() + m.dispatchFailureCount()
                + m.abandonedCount() + m.queueDepth() + m.inFlightCount());
    }

    @FunctionalInterface
    private interface Producer {
        void run(int producer);
    }

    private static void runProducers(int count, Producer work) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        try {
            for (int p = 0; p < count; p++) {
                int producer = p;
                jobs.add(workers.submit(() -> {
                    ready.countDown();
                    await(start);
                    work.run(producer);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> job : jobs) job.get(20, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test gate timed out");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(failure);
        }
    }

    private static final class GateAppender implements Appender {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ConcurrentLinkedQueue<String> messages = new ConcurrentLinkedQueue<>();
        @Override public void append(LogEvent event) {
            entered.countDown();
            await(release);
            messages.add(event.message());
        }
    }
}
