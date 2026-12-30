package com.enterprise.logging.core;

import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.ConsoleAppender;
import com.enterprise.logging.core.appender.FileAppender;
import com.enterprise.logging.core.formatter.JsonFormatter;
import com.enterprise.logging.core.formatter.PlainTextFormatter;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Runnable demonstration of independently interchangeable output destinations
 * and formats, using only synthetic messages and Core Java.
 */
public final class LoggingDemo {

    private LoggingDemo() {}

    public static void main(String[] args) throws IOException {
        Path logFile = Path.of("build", "demo-logs", "policy-service.jsonl");
        ConsoleAppender console = new ConsoleAppender(new PlainTextFormatter());

        try (FileAppender file = new FileAppender(logFile, new JsonFormatter())) {
            Logger consoleLogger = new SynchronousLogger(
                    "policy-service", "PolicyService", LogLevel.INFO, console);
            Logger fileLogger = new SynchronousLogger(
                    "policy-service", "PolicyService", LogLevel.INFO, file);

            logExamples(consoleLogger);
            logExamples(fileLogger);
        }

        System.out.println("JSON log written to " + logFile.toAbsolutePath());
    }

    private static void logExamples(Logger logger) {
        logger.debug("This message is filtered out");
        logger.info("Creating policy");
        logger.warn("Policy validation took longer than expected");
        logger.error("Policy creation failed", new IllegalStateException("Demo failure"));
    }
}
