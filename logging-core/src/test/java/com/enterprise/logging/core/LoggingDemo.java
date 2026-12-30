package com.enterprise.logging.core;

import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.ConsoleAppender;
import com.enterprise.logging.core.appender.FileAppender;
import com.enterprise.logging.core.formatter.JsonFormatter;
import com.enterprise.logging.core.formatter.PlainTextFormatter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * One application runtime owns the destinations; multiple named loggers
 * share them, and each enabled logging call fans out to both.
 */
public final class LoggingDemo {

    private LoggingDemo() {}

    public static void main(String[] args) throws IOException {
        Path logFile = Path.of("build", "demo-logs", "policy-service.jsonl");
        LoggingConfiguration configuration = new LoggingConfiguration("policy-service", LogLevel.INFO);

        try (LoggingRuntime runtime = new LoggingRuntime(configuration, List.of(
                new ConsoleAppender(new PlainTextFormatter()),
                new FileAppender(logFile, new JsonFormatter())))) {

            LoggerFactory factory = runtime.getLoggerFactory();
            Logger policyLogger = factory.getLogger("PolicyService");
            Logger validatorLogger = factory.getLogger("PolicyValidator");

            policyLogger.debug("This message is filtered out");
            policyLogger.info("Creating policy");
            validatorLogger.warn("Policy validation took longer than expected");
            policyLogger.error("Policy creation failed", new IllegalStateException("Demo failure"));
        }

        System.out.println("JSON log written to " + logFile.toAbsolutePath());
    }
}
