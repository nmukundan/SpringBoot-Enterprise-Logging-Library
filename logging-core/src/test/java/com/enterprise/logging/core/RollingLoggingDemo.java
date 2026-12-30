package com.enterprise.logging.core;

import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.ConsoleAppender;
import com.enterprise.logging.core.appender.RollingFileAppender;
import com.enterprise.logging.core.appender.RollingFileConfiguration;
import com.enterprise.logging.core.formatter.JsonFormatter;
import com.enterprise.logging.core.formatter.PlainTextFormatter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

public final class RollingLoggingDemo {
    private RollingLoggingDemo() {}

    public static void main(String[] args) throws Exception {
        Path base = Files.createDirectories(Path.of("build", "demo-logs"));
        Path directory = Files.createTempDirectory(base, "rotation-");
        Path target = directory.resolve("policy-service.jsonl");

        try (LoggingRuntime runtime = LoggingRuntime.asynchronous(
                new LoggingConfiguration("policy-service", LogLevel.INFO),
                List.of(new ConsoleAppender(new PlainTextFormatter()),
                        new RollingFileAppender(target, new JsonFormatter(),
                                new RollingFileConfiguration(1024, Duration.ofDays(1), 2))))) {
            Logger policy = runtime.getLogger("PolicyService");
            Logger validator = runtime.getLogger("PolicyValidator");
            policy.debug("Filtered before level change");
            runtime.setThreshold(LogLevel.DEBUG);
            policy.debug("Enabled without recreating logger");
            runtime.setLoggerThreshold("PolicyValidator", LogLevel.WARN);
            validator.info("Filtered by named override");
            validator.warn("Named override permits warnings");
            runtime.clearLoggerThreshold("PolicyValidator");
            validator.debug("Back to runtime default");
            for (int i = 1; i <= 18; i++) {
                policy.info("Rotation demonstration event " + i);
            }
        }

        System.out.println("Retained files in " + directory.toAbsolutePath());
        try (var entries = Files.list(directory)) {
            for (Path path : entries.sorted().toList()) {
                System.out.println(path.getFileName() + " (" + Files.size(path) + " bytes)");
            }
        }
    }
}
