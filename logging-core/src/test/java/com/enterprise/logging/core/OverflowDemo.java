package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Deterministically saturates a tiny queue to compare overflow policies. */
public final class OverflowDemo {
    private OverflowDemo() {}

    public static void main(String[] args) throws Exception {
        demonstrate(OverflowPolicy.DROP_NEW, Duration.ZERO);
        demonstrate(OverflowPolicy.BLOCK_WITH_TIMEOUT, Duration.ofMillis(200));
        demonstrate(OverflowPolicy.WAIT_FOR_WARN_ERROR, Duration.ofSeconds(5));
    }

    private static void demonstrate(OverflowPolicy policy, Duration maxWait) throws Exception {
        System.out.println("\n--- " + policy + " ---");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ConcurrentLinkedQueue<String> delivered = new ConcurrentLinkedQueue<>();
        Appender sink = event -> {
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Demo gate was not released");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted demo");
            }
            delivered.add(event.level() + ": " + event.message());
        };

        LoggingRuntime runtime = LoggingRuntime.asynchronous(
                new LoggingConfiguration("policy-service", LogLevel.INFO), List.of(sink),
                new AsyncLoggingConfiguration(1, policy, maxWait));
        ExecutorService producer = Executors.newSingleThreadExecutor();
        try {
            Logger logger = runtime.getLogger("OverflowDemo");
            logger.info("in-flight");
            if (!entered.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Consumer did not start");
            }
            logger.info("queued");

            if (policy == OverflowPolicy.WAIT_FOR_WARN_ERROR) {
                logger.info("extra INFO dropped");
                Future<?> warning = producer.submit(() -> logger.warn("WARN waits for space"));
                long start = System.nanoTime();
                while (runtime.getAsyncQueueMetrics().waitingProducers() == 0) {
                    if (warning.isDone() || System.nanoTime() - start > TimeUnit.SECONDS.toNanos(3)) {
                        throw new IllegalStateException("Expected warning to wait");
                    }
                    Thread.sleep(2);
                }
                printMetrics("While WARN is waiting", runtime.getAsyncQueueMetrics());
                release.countDown();
                warning.get(5, TimeUnit.SECONDS);
            } else {
                logger.warn("extra WARN");
                printMetrics("While queue is full", runtime.getAsyncQueueMetrics());
            }
        } finally {
            release.countDown();
            producer.shutdownNow();
            runtime.close();
        }

        System.out.println("Delivered: " + delivered);
        printMetrics("After drain", runtime.getAsyncQueueMetrics());
    }

    private static void printMetrics(String label, AsyncQueueMetrics metrics) {
        System.out.printf("%s: depth=%d/%d peak=%d waiting=%d enqueued=%d full=%d drops=%d timeouts=%d%n",
                label, metrics.queueDepth(), metrics.queueCapacity(), metrics.highWaterMark(),
                metrics.waitingProducers(), metrics.enqueuedCount(), metrics.fullQueueEncounterCount(),
                metrics.droppedFullCount(), metrics.timedOutCount());
    }
}
