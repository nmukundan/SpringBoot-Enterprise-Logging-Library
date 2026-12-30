package com.enterprise.logging.core;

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

/**
 * Named loggers share destinations and attach request context on both the
 * original thread and a reused executor thread.
 */
public final class LoggingDemo {

    private LoggingDemo() {}

    public static void main(String[] args) throws Exception {
        Path logFile = Path.of("build", "demo-logs", "policy-service.jsonl");
        LoggingConfiguration configuration = new LoggingConfiguration("policy-service", LogLevel.INFO);

        try (LoggingRuntime runtime = new LoggingRuntime(configuration, List.of(
                new ConsoleAppender(new PlainTextFormatter()),
                new FileAppender(logFile, new JsonFormatter())))) {

            LoggerFactory factory = runtime.getLoggerFactory();
            Logger policyLogger = factory.getLogger("PolicyService");
            Logger validatorLogger = factory.getLogger("PolicyValidator");
            ExecutorService executor = Executors.newSingleThreadExecutor();

            try {
                try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                        "correlationId", "CORR-1001", "requestId", "REQ-1001"))) {
                    policyLogger.debug("This message is filtered out");
                    policyLogger.info("Creating policy");

                    executor.submit(CustomMDC.wrap(() ->
                            validatorLogger.warn("Policy validation took longer than expected")))
                            .get(5, TimeUnit.SECONDS);

                    policyLogger.error("Policy creation failed", new IllegalStateException("Demo failure"));
                }

                // The same executor thread is reused, but the prior request's
                // context was restored/cleared by the wrapper.
                executor.submit(() -> validatorLogger.info("Background task without request context"))
                        .get(5, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
        }

        System.out.println("JSON log written to " + logFile.toAbsolutePath());
    }
}
