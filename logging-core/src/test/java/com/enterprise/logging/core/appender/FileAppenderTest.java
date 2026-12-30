package com.enterprise.logging.core.appender;

import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.core.SynchronousLogger;
import com.enterprise.logging.core.formatter.JsonFormatter;
import com.enterprise.logging.core.formatter.PlainTextFormatter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class FileAppenderTest {

    @TempDir
    Path directory;

    @Test
    void createsParentDirectoriesWritesUtf8AndFlushesEachEvent() throws IOException {
        Path path = directory.resolve("nested").resolve("logs.jsonl");
        JsonFormatter formatter = new JsonFormatter();
        LogEvent first = event("café");
        LogEvent second = event("second\nline");

        try (FileAppender appender = new FileAppender(path, formatter)) {
            appender.append(first);
            appender.append(second);

            assertEquals(formatter.format(first) + "\n" + formatter.format(second) + "\n",
                    Files.readString(path, StandardCharsets.UTF_8));
        }
    }

    @Test
    void reopeningAppendsWithoutTruncatingExistingContent() throws IOException {
        Path path = directory.resolve("logs.txt");
        PlainTextFormatter formatter = new PlainTextFormatter();

        try (FileAppender appender = new FileAppender(path, formatter)) {
            appender.append(event("first"));
        }
        try (FileAppender appender = new FileAppender(path, formatter)) {
            appender.append(event("second"));
        }

        assertEquals(List.of(formatter.format(event("first")), formatter.format(event("second"))),
                Files.readAllLines(path, StandardCharsets.UTF_8));
    }

    @Test
    void supportsConcurrentWritesWithoutInterleavingOrLosingRecords() throws Exception {
        Path path = directory.resolve("concurrent.jsonl");
        JsonFormatter formatter = new JsonFormatter();
        int count = 200;

        try (FileAppender appender = new FileAppender(path, formatter)) {
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Callable<Void>> tasks = IntStream.range(0, count)
                        .mapToObj(i -> (Callable<Void>) () -> {
                            appender.append(event("message-" + i));
                            return null;
                        }).toList();

                for (Future<Void> future : pool.invokeAll(tasks, 10, TimeUnit.SECONDS)) {
                    future.get();
                }
            } finally {
                pool.shutdownNow();
            }
        }

        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        Set<String> expected = IntStream.range(0, count)
                .mapToObj(i -> formatter.format(event("message-" + i)))
                .collect(Collectors.toSet());

        assertEquals(count, lines.size());
        assertEquals(expected, new HashSet<>(lines));
    }

    @Test
    void closeIsIdempotentAndSubsequentWritesAreCountedAsFailures() throws IOException {
        Path path = directory.resolve("closed.txt");
        FileAppender appender = new FileAppender(path, new PlainTextFormatter());
        SynchronousLogger logger = new SynchronousLogger("policy-service", "PolicyService",
                LogLevel.INFO, appender);

        appender.close();
        assertDoesNotThrow(appender::close);
        assertThrows(IllegalStateException.class, () -> appender.append(event("closed")));
        assertDoesNotThrow(() -> logger.info("closed"));

        assertEquals(1, logger.getSinkFailureCount());
        assertEquals("", Files.readString(path));
    }

    @Test
    void failsExplicitlyWhenTargetCannotBeOpened() {
        assertThrows(IOException.class, () -> new FileAppender(directory, new JsonFormatter()));
    }

    private static LogEvent event(String message) {
        return new LogEvent(Instant.EPOCH, LogLevel.INFO, "policy-service",
                "PolicyService", "main", message, Map.of(), null);
    }
}
