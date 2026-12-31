package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.ConsoleAppender;
import com.enterprise.logging.core.formatter.PlainTextFormatter;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class ShutdownDemo {
    private ShutdownDemo() {}

    public static void main(String[] args) throws Exception {
        LoggingConfiguration config = new LoggingConfiguration("policy-service", LogLevel.INFO);
        Appender failing = event -> { throw new IllegalStateException("synthetic failure"); };
        try (LoggingRuntime runtime = LoggingRuntime.asynchronous(config,
                List.of(failing, new ConsoleAppender(new PlainTextFormatter())))) {
            runtime.getLogger("PolicyService").info("Healthy destination still receives this");
            System.out.println("Graceful shutdown: " + runtime.shutdown(Duration.ofSeconds(2)));
            System.out.println("Destination metrics: " + runtime.getAppenderMetrics());
        }

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Appender slow = new Appender() {
            @Override public void append(LogEvent event) {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Demo gate timed out");
                    }
                } catch (InterruptedException interruption) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interruption);
                }
                System.out.println("Completed in-flight: " + event.message());
            }
        };

        LoggingRuntime runtime = LoggingRuntime.asynchronous(config, List.of(slow),
                AsyncLoggingConfiguration.dropNew(4));
        try {
            Logger logger = runtime.getLogger("PolicyService");
            logger.info("in-flight");
            if (!entered.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Dispatcher did not start");
            }
            logger.info("pending 1");
            logger.info("pending 2");
            System.out.println("Bounded shutdown: " + runtime.shutdown(Duration.ofMillis(100)));
            System.out.println("Queue metrics: " + runtime.getAsyncQueueMetrics());
        } finally {
            release.countDown();
            System.out.println("Eventual termination: " + runtime.shutdown(Duration.ofSeconds(5)));
        }
    }
}
