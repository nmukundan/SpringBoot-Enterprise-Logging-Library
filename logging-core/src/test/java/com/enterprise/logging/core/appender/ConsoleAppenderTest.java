package com.enterprise.logging.core.appender;

import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.core.SynchronousLogger;
import com.enterprise.logging.core.formatter.JsonFormatter;
import com.enterprise.logging.core.formatter.PlainTextFormatter;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleAppenderTest {

    @Test
    void writesOneFormattedLineAndLeavesCallerOwnedStreamOpen() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream output = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        JsonFormatter formatter = new JsonFormatter();
        ConsoleAppender appender = new ConsoleAppender(output, formatter);
        LogEvent event = event("café\nnext");

        appender.append(event);
        appender.close();
        output.println("still open");

        assertEquals(formatter.format(event) + System.lineSeparator()
                + "still open" + System.lineSeparator(), bytes.toString(StandardCharsets.UTF_8));
    }

    @Test
    void reportsPrintStreamErrorsForTheLoggerToIsolate() {
        PrintStream failingStream = new PrintStream(new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                throw new IOException("simulated failure");
            }
        });

        ConsoleAppender appender = new ConsoleAppender(failingStream, new PlainTextFormatter());
        assertThrows(UncheckedIOException.class, () -> appender.append(event("failure")));

        SynchronousLogger logger = new SynchronousLogger(
                "policy-service", "PolicyService", LogLevel.INFO, appender);
        assertDoesNotThrow(() -> logger.info("failure"));
        assertEquals(1, logger.getSinkFailureCount());
    }

    @Test
    void loggerUsesAppenderDirectlyAndFiltersDisabledEvents() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ConsoleAppender appender = new ConsoleAppender(
                new PrintStream(bytes, true, StandardCharsets.UTF_8), new PlainTextFormatter());
        SynchronousLogger logger = new SynchronousLogger("policy-service", "PolicyService",
                LogLevel.INFO, appender);

        logger.debug("filtered");
        logger.info("accepted");

        String text = bytes.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("message=\"accepted\""));
        assertFalse(text.contains("filtered"));
        assertEquals(1, text.lines().count());
    }

    private static LogEvent event(String message) {
        return new LogEvent(Instant.EPOCH, LogLevel.INFO, "policy-service",
                "PolicyService", "main", message, Map.of(), null);
    }
}
