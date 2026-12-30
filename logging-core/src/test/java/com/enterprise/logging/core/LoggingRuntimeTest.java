package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.FileAppender;
import com.enterprise.logging.core.formatter.JsonFormatter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class LoggingRuntimeTest {

    private static final LoggingConfiguration CONFIG =
            new LoggingConfiguration("policy-service", LogLevel.INFO);
    private static final Clock CLOCK = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);

    @TempDir
    Path directory;

    @Test
    void reusesNamedAndClassLoggersWithinEachRuntimeButNotAcrossRuntimes() {
        try (LoggingRuntime first = new LoggingRuntime(CONFIG, List.of(new RecordingAppender()));
             LoggingRuntime second = new LoggingRuntime(CONFIG, List.of(new RecordingAppender()))) {

            Logger named = first.getLogger("PolicyService");
            assertSame(named, first.getLoggerFactory().getLogger("PolicyService"));
            assertNotSame(named, first.getLogger("PolicyValidator"));
            assertNotSame(named, second.getLogger("PolicyService"));

            Logger byClass = first.getLogger(LoggingRuntimeTest.class);
            assertSame(byClass, first.getLogger(LoggingRuntimeTest.class.getName()));
            assertEquals(LoggingRuntimeTest.class.getName(), byClass.getName());
        }
    }

    @Test
    void validatesConfigurationAndLoggerNames() {
        assertThrows(IllegalArgumentException.class, () -> new LoggingConfiguration(" ", LogLevel.INFO));
        assertThrows(NullPointerException.class, () -> new LoggingConfiguration("policy", null));

        try (LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(new RecordingAppender()))) {
            assertThrows(IllegalArgumentException.class, () -> runtime.getLogger(" "));
            assertThrows(NullPointerException.class, () -> runtime.getLogger((String) null));
            assertThrows(NullPointerException.class, () -> runtime.getLogger((Class<?>) null));
        }
    }

    @Test
    void fansOutSameImmutableEventToEveryDestinationWithConfiguredLevel() {
        RecordingAppender console = new RecordingAppender();
        RecordingAppender file = new RecordingAppender();

        try (LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(console, file), CLOCK)) {
            Logger logger = runtime.getLogger("PolicyService");
            logger.debug("filtered");
            logger.info("accepted");

            assertEquals(1, console.events.size());
            assertEquals(1, file.events.size());
            LogEvent event = console.events.peek();
            assertSame(event, file.events.peek());
            assertEquals("policy-service", event.serviceName());
            assertEquals("PolicyService", event.loggerName());
            assertEquals("accepted", event.message());
            assertEquals(Instant.EPOCH, event.timestamp());
        }
    }

    @Test
    void concurrentFactoryLookupAlwaysReturnsSameNamedLogger() throws Exception {
        try (LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(new RecordingAppender()))) {
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Callable<Logger>> tasks = IntStream.range(0, 200)
                        .mapToObj(i -> (Callable<Logger>) () -> runtime.getLogger("SharedLogger"))
                        .toList();

                List<Future<Logger>> results = pool.invokeAll(tasks, 10, TimeUnit.SECONDS);
                Logger expected = results.get(0).get();
                for (Future<Logger> result : results) {
                    assertSame(expected, result.get());
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void oneFailedDestinationDoesNotPreventOtherDestinationsFromReceivingEvent() {
        Appender failingFirst = event -> { throw new IllegalStateException("first failure"); };
        RecordingAppender healthy = new RecordingAppender();
        Appender failingLast = event -> { throw new IllegalStateException("last failure"); };

        try (LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(failingFirst, healthy, failingLast))) {
            SynchronousLogger logger = (SynchronousLogger) runtime.getLogger("PolicyService");

            assertDoesNotThrow(() -> logger.info("created"));
            assertEquals(1, healthy.events.size());
            assertEquals(2, runtime.getAppenderFailureCount());
            assertEquals(1, logger.getSinkFailureCount());
        }
    }

    @Test
    void closedRuntimeRejectsFactoryLookupsAndCountsExistingLoggerCalls() {
        RecordingAppender first = new RecordingAppender();
        RecordingAppender second = new RecordingAppender();
        LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(first, second));
        LoggerFactory factory = runtime.getLoggerFactory();
        SynchronousLogger logger = (SynchronousLogger) factory.getLogger("PolicyService");

        logger.info("before closure");
        runtime.close();
        runtime.close();

        assertTrue(runtime.isClosed());
        assertEquals(1, first.closes.get());
        assertEquals(1, second.closes.get());
        assertThrows(IllegalStateException.class, () -> factory.getLogger("new logger"));
        assertThrows(IllegalStateException.class, () -> runtime.getLogger("PolicyService"));
        assertDoesNotThrow(() -> logger.info("after closure"));
        logger.debug("disabled after closure");

        assertEquals(1, first.events.size());
        assertEquals(1, second.events.size());
        assertEquals(1, runtime.getRejectedAfterCloseCount());
        assertEquals(0, runtime.getAppenderFailureCount());
        assertEquals(0, runtime.getCloseFailureCount());
        assertEquals(1, logger.getSinkFailureCount());
    }

    @Test
    void closeWaitsForInFlightSynchronousDispatch() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closing = new CountDownLatch(1);
        AtomicBoolean appendFinished = new AtomicBoolean();
        AtomicBoolean childClosed = new AtomicBoolean();

        Appender slow = new Appender() {
            @Override
            public void append(LogEvent event) {
                entered.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS), "test must release append");
                    appendFinished.set(true);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted");
                }
            }

            @Override
            public void close() {
                assertTrue(appendFinished.get(), "close must not race an in-flight append");
                childClosed.set(true);
            }
        };

        LoggingRuntime runtime = new LoggingRuntime(CONFIG, List.of(slow));
        Logger logger = runtime.getLogger("PolicyService");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> writing = pool.submit(() -> logger.info("in flight"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            Future<?> shutdown = pool.submit(() -> {
                closing.countDown();
                runtime.close();
            });
            assertTrue(closing.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> shutdown.get(150, TimeUnit.MILLISECONDS));
            assertFalse(childClosed.get());

            release.countDown();
            writing.get(5, TimeUnit.SECONDS);
            shutdown.get(5, TimeUnit.SECONDS);

            assertTrue(childClosed.get());
            assertTrue(runtime.isClosed());
        } finally {
            release.countDown();
            pool.shutdownNow();
            runtime.close();
        }
    }

    @Test
    void multipleNamedLoggersShareSingleRealFileDestination() throws Exception {
        Path path = directory.resolve("shared.jsonl");

        try (LoggingRuntime runtime = new LoggingRuntime(CONFIG,
                List.of(new FileAppender(path, new JsonFormatter())), CLOCK)) {
            runtime.getLogger("PolicyService").info("policy created");
            runtime.getLogger("PolicyValidator").warn("slow validation");
        }

        List<String> lines = Files.readAllLines(path);
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains("\"logger\":\"PolicyService\""));
        assertTrue(lines.get(1).contains("\"logger\":\"PolicyValidator\""));
        assertTrue(lines.get(0).contains("\"message\":\"policy created\""));
        assertTrue(lines.get(1).contains("\"message\":\"slow validation\""));
    }

    private static final class RecordingAppender implements Appender {
        private final ConcurrentLinkedQueue<LogEvent> events = new ConcurrentLinkedQueue<>();
        private final AtomicInteger closes = new AtomicInteger();

        @Override
        public void append(LogEvent event) {
            events.add(event);
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }
}
