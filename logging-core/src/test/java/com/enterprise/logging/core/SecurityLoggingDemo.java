package com.enterprise.logging.core;

import com.enterprise.logging.api.CustomMDC;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.ConsoleAppender;
import com.enterprise.logging.core.formatter.JsonFormatter;

import java.util.List;
import java.util.Map;

/** Synthetic data only: never feed real credentials to a demo. */
public final class SecurityLoggingDemo {
    private SecurityLoggingDemo() {}

    public static void main(String[] args) {
        try (LoggingRuntime runtime = LoggingRuntime.asynchronous(
                new LoggingConfiguration("policy-service", LogLevel.INFO),
                List.of(new ConsoleAppender(new JsonFormatter())));
             CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
                     "correlationId", "CORR-1001", "requestId", "REQ-1001",
                     "password", "demo-password", "customerName", "demo-customer"))) {
            Logger logger = runtime.getLogger("PolicyService");
            logger.info("Creating policy password=demo-password");
            IllegalStateException failure = new IllegalStateException(
                    "token=demo-token", new IllegalArgumentException("apiKey=demo-key"));
            failure.addSuppressed(new RuntimeException("password=demo-extra"));
            logger.error("Validation failed: Bearer demo-bearer", failure);
            logger.info("x".repeat(5000));
        }
    }
}
