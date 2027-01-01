package com.enterprise.logging.consumer;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.LoggingConfiguration;
import com.enterprise.logging.core.LoggingRuntime;
import com.enterprise.logging.core.appender.ConsoleAppender;
import com.enterprise.logging.core.formatter.JsonFormatter;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Separate application resolving the published artifacts, not their source. */
public final class PolicyConsumer {
    private PolicyConsumer() {}

    public static void main(String[] args) throws Exception {
        verifyJar(Logger.class, "logging-api");
        verifyJar(LoggingRuntime.class, "logging-core");

        var recorded = new ConcurrentLinkedQueue<LogEvent>();
        try (LoggingRuntime runtime = LoggingRuntime.asynchronous(
                new LoggingConfiguration("external-policy-service", LogLevel.INFO),
                List.<Appender>of(new ConsoleAppender(new JsonFormatter()), recorded::add))) {
            Logger logger = runtime.getLogger(PolicyConsumer.class);
            try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                    "requestId", "REQ-PUBLISHED-1",
                    "correlationId", "CORR-PUBLISHED-1",
                    "password", "synthetic-demo-only"))) {
                logger.debug("filtered");
                logger.info("Policy created password=synthetic-demo-only");
            }
            if (!runtime.shutdown(Duration.ofSeconds(5)).completedSuccessfully()) {
                throw new IllegalStateException("Published runtime did not terminate cleanly");
            }
            if (recorded.size() != 1 || runtime.getAsyncQueueMetrics().successfulDispatchCount() != 1) {
                throw new IllegalStateException("Unexpected delivery from published library");
            }
            LogEvent event = recorded.element();
            if (!event.context().equals(Map.of("requestId", "REQ-PUBLISHED-1",
                    "correlationId", "CORR-PUBLISHED-1"))
                    || !event.message().equals("Policy created password=[REDACTED]")) {
                throw new IllegalStateException("Published library did not preserve its logging policy");
            }
        }
        System.out.println("PUBLISHED CONSUMER VERIFIED: both versioned JARs resolved and logging succeeded.");
    }

    private static void verifyJar(Class<?> type, String artifact) throws Exception {
        Path location = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        String name = location.getFileName().toString();
        if (!name.startsWith(artifact + "-") || !name.endsWith(".jar")) {
            throw new IllegalStateException("Expected published " + artifact + " JAR, not project classes");
        }
        System.out.println(artifact + " loaded from " + name);
    }
}
