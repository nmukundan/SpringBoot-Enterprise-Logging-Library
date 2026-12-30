package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.ConsoleAppender;
import com.enterprise.logging.core.appender.FileAppender;
import com.enterprise.logging.core.formatter.JsonFormatter;
import com.enterprise.logging.core.formatter.PlainTextFormatter;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Compare producer thread names recorded in events with the actual I/O worker. */
public final class AsyncLoggingDemo {
    private AsyncLoggingDemo() {}

    public static void main(String[] args) throws Exception {
        Path logFile = Path.of("build", "demo-logs", "policy-service-async.jsonl");
        Appender observer = event -> System.out.printf("Dispatch thread=%s | producer thread=%s%n",
                Thread.currentThread().getName(), event.threadName());

        LoggingRuntime runtime = LoggingRuntime.asynchronous(
                new LoggingConfiguration("policy-service", LogLevel.INFO), List.of(
                        observer,
                        new ConsoleAppender(new PlainTextFormatter()),
                        new FileAppender(logFile, new JsonFormatter())));

        try (runtime) {
            Logger policy = runtime.getLogger("PolicyService");
            Logger validator = runtime.getLogger("PolicyValidator");
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                        "requestId", "REQ-1001", "correlationId", "CORR-1001"))) {
                    policy.debug("Filtered before queueing");
                    policy.info("Creating policy");
                    executor.submit(CustomMDC.wrap(() -> validator.warn("Validating on application worker")))
                            .get(5, TimeUnit.SECONDS);
                    policy.error("Policy creation failed", new IllegalStateException("Demo failure"));
                }
                executor.submit(() -> validator.info("Background task without request context"))
                        .get(5, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
            System.out.println("Producer calls returned; closing runtime drains the queue.");
        }

        System.out.printf("Enqueued=%d, dropped=%d, dispatch failures=%d%n",
                runtime.getEnqueuedCount(), runtime.getDroppedFullCount(), runtime.getDispatchFailureCount());
        System.out.println("JSON log written to " + logFile.toAbsolutePath());
    }
}
