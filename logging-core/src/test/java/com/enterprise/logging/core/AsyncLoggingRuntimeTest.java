package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class AsyncLoggingRuntimeTest {

    private static final LoggingConfiguration CONFIG =
            new LoggingConfiguration("policy-service", LogLevel.INFO);
    private static final Clock CLOCK = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);

    @BeforeEach
    void beforeTest() {
        CustomMDC.clear();
    }

    @AfterEach
    void afterTest() {
        CustomMDC.clear();
    }

    @Test
    void synchronousDefaultRemainsCompatibleAndAsyncFactoryIsOptIn() {
        Appender syncSink = event -> {};
        try (LoggingRuntime sync = new LoggingRuntime(CONFIG, List.of(syncSink));
             LoggingRuntime async = LoggingRuntime.asynchronous(CONFIG, List.of(event -> {}))) {
            assertFalse(sync.isAsynchronous());
            assertInstanceOf(SynchronousLogger.class, sync.getLogger("PolicyService"));
            assertEquals(0, sync.getEnqueuedCount());
            assertTrue(async.isAsynchronous());
            Logger logger = async.getLogger("PolicyService");
            assertInstanceOf(AsyncLogger.class, logger);
            assertSame(logger, async.getLoggerFactory().getLogger("PolicyService"));
        }
    }

    @Test
    void producerReturnsWhileDispatcherIsStillBlockedInAppender() throws Exception {
        BlockingAppender blocked = new BlockingAppender();
        LoggingRuntime runtime = runtime(8, blocked);
        ExecutorService producer = Executors.newSingleThreadExecutor();

        try {
            Logger logger = runtime.getLogger("PolicyService");
            Future<?> call = producer.submit(() -> logger.info("first"));
            assertTrue(blocked.entered.await(5, TimeUnit.SECONDS));
            // The I/O worker cannot finish until released, but producer returns.
            call.get(5, TimeUnit.SECONDS);
            assertTrue(blocked.events.isEmpty());
            assertEquals(1, runtime.getEnqueuedCount());
        } finally {
            blocked.release.countDown();
            producer.shutdownNow();
            runtime.close();
        }

        assertEquals(List.of("first"), blocked.events.stream().map(LogEvent::message).toList());
    }

    @Test
    void capturesProducerTimestampThreadMdcAndExceptionBeforeQueueing() throws Exception {
        BlockingAppender blocked = new BlockingAppender();
        LoggingRuntime runtime = runtime(8, blocked);
        String producerThread = Thread.currentThread().getName();

        try {
            Logger logger = runtime.getLogger("PolicyService");
            logger.info("block worker");
            assertTrue(blocked.entered.await(5, TimeUnit.SECONDS));

            try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                    "requestId", "REQ-1", "correlationId", "CORR-1"))) {
                IllegalStateException failure = new IllegalStateException("demo failure");
                logger.error("queued while I/O is blocked", failure);
                CustomMDC.put("requestId", "REQ-2");
                failure.setStackTrace(new StackTraceElement[0]);
            }
            assertTrue(CustomMDC.snapshot().isEmpty());
        } finally {
            blocked.release.countDown();
            runtime.close();
        }

        List<LogEvent> events = List.copyOf(blocked.events);
        assertEquals(2, events.size());
        LogEvent event = events.get(1);
        assertEquals(Instant.EPOCH, event.timestamp());
        assertEquals(producerThread, event.threadName());
        assertNotEquals(producerThread, blocked.dispatchThread.get());
        assertTrue(blocked.dispatchThread.get().startsWith("enterprise-log-dispatcher-"));
        assertEquals(Map.of("requestId", "REQ-1", "correlationId", "CORR-1"), event.context());
        assertEquals("java.lang.IllegalStateException", event.exception().type());
        assertEquals("demo failure", event.exception().message());
        assertEquals(2, runtime.getEnqueuedCount());
    }

    @Test
    void namedLoggersShareSingleConsumerAndSameEventsReachAllDestinationsInQueueOrder() {
        ConcurrentLinkedQueue<LogEvent> first = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<LogEvent> second = new ConcurrentLinkedQueue<>();
        Set<Thread> dispatchThreads = ConcurrentHashMap.newKeySet();
        Appender one = event -> {
            dispatchThreads.add(Thread.currentThread());
            assertTrue(CustomMDC.snapshot().isEmpty());
            first.add(event);
        };
        Appender two = event -> {
            dispatchThreads.add(Thread.currentThread());
            second.add(event);
        };
        LoggingRuntime runtime = runtime(8, one, two);

        try (runtime; CustomMDC.Scope ignored = CustomMDC.withContext(Map.of("requestId", "REQ-1"))) {
            runtime.getLogger("PolicyService").info("one");
            runtime.getLogger("PolicyValidator").warn("two");
            runtime.getLogger("PolicyService").error("three");
        }

        List<LogEvent> actual = List.copyOf(first);
        assertEquals(List.of("one", "two", "three"), actual.stream().map(LogEvent::message).toList());
        assertEquals(List.of("PolicyService", "PolicyValidator", "PolicyService"),
                actual.stream().map(LogEvent::loggerName).toList());
        assertEquals(3, second.size());
        List<LogEvent> mirror = List.copyOf(second);
        for (int i = 0; i < actual.size(); i++) {
            assertSame(actual.get(i), mirror.get(i));
            assertEquals("REQ-1", actual.get(i).context().get("requestId"));
        }
        assertEquals(1, dispatchThreads.size());
        assertEquals(3, runtime.getEnqueuedCount());
        assertEquals(0, runtime.getDispatchFailureCount());
    }

    @Test
    void filtersDisabledLevelsBeforeEventCreationOrQueueAdmission() {
        ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        LoggingRuntime runtime = runtime(8, events::add);
        RuntimeException unused = new RuntimeException("unused") {
            @Override
            public String getMessage() {
                throw new AssertionError("Disabled event must not capture exception");
            }
        };

        try (runtime) {
            Logger logger = runtime.getLogger("PolicyService");
            assertFalse(logger.isEnabled(LogLevel.DEBUG));
            logger.log(LogLevel.DEBUG, "filtered", unused);
            logger.info("accepted");
        }

        assertEquals(1, runtime.getEnqueuedCount());
        assertEquals(1, events.size());
        assertEquals("accepted", events.peek().message());
    }

    @Test
    void ordinaryAppenderFailureDoesNotStopWorkerOrPreventOtherDestinations() {
        ConcurrentLinkedQueue<LogEvent> healthy = new ConcurrentLinkedQueue<>();
        Appender failingOnce = event -> {
            if (event.message().equals("first")) {
                throw new IllegalStateException("simulated sink failure");
            }
        };

        LoggingRuntime runtime = runtime(8, failingOnce, healthy::add);
        try (runtime) {
            Logger logger = runtime.getLogger("PolicyService");
            assertDoesNotThrow(() -> logger.info("first"));
            logger.info("second");
        }

        assertEquals(List.of("first", "second"), healthy.stream().map(LogEvent::message).toList());
        assertEquals(1, runtime.getDispatchFailureCount());
        assertEquals(1, runtime.getAppenderFailureCount());
        assertEquals(0, runtime.getAbandonedCount());
    }

    @Test
    void orderlyCloseDrainsQueueClosesChildrenOnceAndRejectsLateEvents() {
        ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        AtomicInteger closes = new AtomicInteger();
        Appender sink = new Appender() {
            @Override
            public void append(LogEvent event) {
                events.add(event);
            }
            @Override
            public void close() {
                assertEquals(5, events.size(), "destinations must close after queue drain");
                closes.incrementAndGet();
            }
        };

        LoggingRuntime runtime = runtime(8, sink);
        Logger logger = runtime.getLogger("PolicyService");
        try (runtime) {
            for (int i = 0; i < 5; i++) {
                logger.info("event-" + i);
            }
        }

        assertTrue(runtime.isClosed());
        assertEquals(5, events.size());
        assertEquals(5, runtime.getEnqueuedCount());
        assertEquals(0, runtime.getAbandonedCount());
        assertThrows(IllegalStateException.class, () -> runtime.getLogger("Other"));
        assertDoesNotThrow(() -> logger.info("late"));
        logger.debug("disabled late");
        runtime.close();

        assertEquals(5, events.size());
        assertEquals(1, runtime.getRejectedAfterCloseCount());
        assertEquals(1, closes.get());
    }

    @Test
    void boundedQueueDropsNewEventWithoutWaitingForSpace() throws Exception {
        BlockingAppender blocked = new BlockingAppender();
        LoggingRuntime runtime = runtime(2, blocked);
        ExecutorService producer = Executors.newSingleThreadExecutor();

        try {
            Logger logger = runtime.getLogger("PolicyService");
            logger.info("in-flight");
            assertTrue(blocked.entered.await(5, TimeUnit.SECONDS));

            // Worker is blocked in the first event; only two queue slots remain.
            Future<?> submissions = producer.submit(() -> {
                logger.info("queued-1");
                logger.info("queued-2");
                logger.info("dropped");
            });
            submissions.get(5, TimeUnit.SECONDS);

            assertEquals(3, runtime.getEnqueuedCount());
            assertEquals(1, runtime.getDroppedFullCount());
            assertTrue(blocked.events.isEmpty());
        } finally {
            blocked.release.countDown();
            producer.shutdownNow();
            runtime.close();
        }

        assertEquals(List.of("in-flight", "queued-1", "queued-2"),
                blocked.events.stream().map(LogEvent::message).toList());
        assertEquals(0, runtime.getAbandonedCount());
    }

    @Test
    void concurrentProducersDoNotLoseOrDuplicateEventsWhenCapacityIsAvailable() throws Exception {
        int count = 200;
        ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        LoggingRuntime runtime = runtime(count, events::add);
        ExecutorService pool = Executors.newFixedThreadPool(4);

        try (runtime) {
            Logger logger = runtime.getLogger("PolicyService");
            try {
                List<Callable<Void>> tasks = IntStream.range(0, count)
                        .mapToObj(i -> (Callable<Void>) () -> {
                            try (CustomMDC.Scope ignored = CustomMDC.withContext(
                                    Map.of("requestId", "REQ-" + i))) {
                                logger.info("event-" + i);
                            }
                            return null;
                        }).toList();
                for (Future<Void> future : pool.invokeAll(tasks, 10, TimeUnit.SECONDS)) {
                    future.get();
                }
            } finally {
                pool.shutdownNow();
            }
        }

        assertEquals(count, events.size());
        assertEquals(count, runtime.getEnqueuedCount());
        assertEquals(0, runtime.getDroppedFullCount());
        assertEquals(0, runtime.getDispatchFailureCount());
        assertEquals(IntStream.range(0, count).mapToObj(i -> "event-" + i).collect(Collectors.toSet()),
                events.stream().map(LogEvent::message).collect(Collectors.toSet()));
        for (LogEvent event : events) {
            assertEquals(event.message().replace("event-", "REQ-"), event.context().get("requestId"));
        }
    }

    @Test
    void closeReportsChildFailureOnceAndStillClosesRemainingDestinations() {
        AtomicInteger closes = new AtomicInteger();
        Appender failing = new Appender() {
            @Override public void append(LogEvent event) {}
            @Override public void close() { throw new IllegalStateException("child close failed"); }
        };
        Appender healthy = new Appender() {
            @Override public void append(LogEvent event) {}
            @Override public void close() { closes.incrementAndGet(); }
        };

        LoggingRuntime runtime = runtime(8, failing, healthy);
        IllegalStateException error = assertThrows(IllegalStateException.class, runtime::close);
        assertEquals("One or more appenders failed to close", error.getMessage());
        assertTrue(runtime.isClosed());
        assertEquals(1, runtime.getCloseFailureCount());
        assertEquals(1, closes.get());
        assertDoesNotThrow(runtime::close);
    }

    @Test
    void closePreservesCallerInterruptStatusAndStillDrains() {
        ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        LoggingRuntime runtime = runtime(8, events::add);
        try {
            runtime.getLogger("PolicyService").info("accepted");
            Thread.currentThread().interrupt();

            runtime.close();

            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, events.size());
        } finally {
            Thread.interrupted(); // do not leak the interrupted status to JUnit
            runtime.close();
        }
    }

    @Test
    void rejectsNonpositiveQueueCapacityBeforeStartingWorker() {
        assertThrows(IllegalArgumentException.class,
                () -> LoggingRuntime.asynchronous(CONFIG, List.of(event -> {}), CLOCK, 0));
    }

    private static LoggingRuntime runtime(int capacity, Appender... appenders) {
        return LoggingRuntime.asynchronous(CONFIG, List.of(appenders), CLOCK, capacity);
    }

    private static final class BlockingAppender implements Appender {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        private final AtomicReference<String> dispatchThread = new AtomicReference<>();

        @Override
        public void append(LogEvent event) {
            dispatchThread.set(Thread.currentThread().getName());
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test did not release appender");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
            events.add(event);
        }
    }
}
