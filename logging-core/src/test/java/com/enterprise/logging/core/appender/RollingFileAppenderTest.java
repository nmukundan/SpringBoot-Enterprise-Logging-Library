package com.enterprise.logging.core.appender;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.core.LoggingConfiguration;
import com.enterprise.logging.core.LoggingRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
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

class RollingFileAppenderTest {
    @TempDir
    Path directory;

    private static final Instant NOW = Instant.parse("2025-01-01T00:00:00Z");

    @Test
    void rotatesUsingUtf8ByteLengthIncludingLineDelimiterAndPermitsExactFit() throws IOException {
        Path path = directory.resolve("nested/policy.jsonl");
        MutableClock clock = new MutableClock(NOW);
        try (RollingFileAppender rolling = appender(path, 5, 3, clock)) {
            rolling.append(event("éé")); // 4 UTF-8 bytes + newline.
            assertEquals(5, Files.size(path));
            assertFalse(Files.exists(archive(path, 1)));
            rolling.append(event("abc"));
            assertEquals("éé\n", Files.readString(archive(path, 1)));
            assertEquals("abc\n", Files.readString(path));
            assertEquals(4, Files.size(path));
        }
    }

    @Test
    void timeRotationUsesProcessingBucketNotEventTimestampAndDoesNotCreateEmptyFiles() throws IOException {
        Path path = directory.resolve("policy.log");
        MutableClock clock = new MutableClock(NOW);
        try (RollingFileAppender rolling = appender(path, 100, 3, clock)) {
            clock.now = NOW.plusSeconds(120); // No record yet: do not archive an empty file.
            rolling.append(event("first"));
            assertFalse(Files.exists(archive(path, 1)));
            clock.now = NOW.plusSeconds(179);
            rolling.append(event("same bucket"));
            assertFalse(Files.exists(archive(path, 1)));
            clock.now = NOW.plusSeconds(180);
            rolling.append(event("next bucket"));
            assertEquals("first\nsame bucket\n", Files.readString(archive(path, 1)));
            assertEquals("next bucket\n", Files.readString(path));
            clock.now = NOW.plusSeconds(150); // Backward wall-clock jump does not rotate.
            rolling.append(event("clock went back"));
            assertFalse(Files.exists(archive(path, 2)));
        }
    }

    @Test
    void retentionRemovesOnlyOldestRecognizedArchivesAndKeepsActiveFile() throws IOException {
        Path path = directory.resolve("policy.log");
        Path unrelated = directory.resolve("claims.log.roll-0000000000000000001");
        Path malformed = directory.resolve("policy.log.roll-not-an-archive");
        Files.writeString(unrelated, "unrelated");
        Files.writeString(malformed, "unrelated");
        try (RollingFileAppender rolling = appender(path, 2, 2, new MutableClock(NOW))) {
            for (int i = 1; i <= 5; i++) {
                rolling.append(event(String.valueOf(i)));
            }
        }
        assertFalse(Files.exists(archive(path, 1)));
        assertFalse(Files.exists(archive(path, 2)));
        assertEquals("3\n", Files.readString(archive(path, 3)));
        assertEquals("4\n", Files.readString(archive(path, 4)));
        assertEquals("5\n", Files.readString(path));
        assertEquals("unrelated", Files.readString(unrelated));
        assertEquals("unrelated", Files.readString(malformed));
    }

    @Test
    void reopeningRetainsExistingBytesAndContinuesArchiveSequence() throws IOException {
        Path path = directory.resolve("policy.log");
        MutableClock clock = new MutableClock(NOW);
        try (RollingFileAppender rolling = appender(path, 4, 3, clock)) {
            rolling.append(event("aa"));
            rolling.append(event("bb"));
        }
        Files.setLastModifiedTime(path, FileTime.from(NOW));
        try (RollingFileAppender rolling = appender(path, 4, 3, clock)) {
            assertEquals("bb\n", Files.readString(path));
            rolling.append(event("c"));
        }
        assertEquals("aa\n", Files.readString(archive(path, 1)));
        assertEquals("bb\n", Files.readString(archive(path, 2)));
        assertEquals("c\n", Files.readString(path));
    }

    @Test
    void startupPrunesOldArchivesAndRotatesStaleActiveFileOnNextWrite() throws IOException {
        Path path = directory.resolve("policy.log");
        Files.writeString(path, "old active\n");
        Files.setLastModifiedTime(path, FileTime.from(NOW.minusSeconds(60)));
        Files.writeString(archive(path, 1), "oldest");
        Files.writeString(archive(path, 2), "older");
        try (RollingFileAppender rolling = appender(path, 100, 1, new MutableClock(NOW))) {
            assertFalse(Files.exists(archive(path, 1)));
            assertTrue(Files.exists(archive(path, 2)));
            rolling.append(event("new"));
        }
        assertFalse(Files.exists(archive(path, 2)));
        assertEquals("old active\n", Files.readString(archive(path, 3)));
        assertEquals("new\n", Files.readString(path));
    }

    @Test
    void oversizedRecordDoesNotRotateOrTruncateAndIsolatedByRuntime() throws IOException {
        Path path = directory.resolve("policy.log");
        List<LogEvent> mirror = new ArrayList<>();
        try (LoggingRuntime runtime = new LoggingRuntime(
                new LoggingConfiguration("policy-service", LogLevel.INFO),
                List.<Appender>of(appender(path, 4, 2, new MutableClock(NOW)), mirror::add))) {
            runtime.getLogger("Policy").info("abc");
            runtime.getLogger("Policy").info("12345");
            assertEquals(1, runtime.getAppenderFailureCount());
            assertEquals(2, mirror.size());
            assertEquals("abc\n", Files.readString(path));
            assertFalse(Files.exists(archive(path, 1)));
            runtime.getLogger("Policy").info("d");
            assertEquals("abc\n", Files.readString(archive(path, 1)));
            assertEquals("d\n", Files.readString(path));
        }
    }

    @Test
    void serializesConcurrentAppendsAndRotationsWithoutInterleaving() throws Exception {
        Path path = directory.resolve("concurrent.log");
        int count = 120;
        try (RollingFileAppender rolling = appender(path, 32, 100, new MutableClock(NOW))) {
            ExecutorService workers = Executors.newFixedThreadPool(4);
            try {
                List<Callable<Void>> jobs = IntStream.range(0, count)
                        .mapToObj(i -> (Callable<Void>) () -> {
                            rolling.append(event("event-" + i));
                            return null;
                        }).toList();
                for (Future<Void> result : workers.invokeAll(jobs, 10, TimeUnit.SECONDS)) {
                    result.get();
                }
            } finally {
                workers.shutdownNow();
            }
        }
        List<String> lines = new ArrayList<>();
        try (var entries = Files.list(directory)) {
            for (Path file : entries.toList()) {
                assertTrue(Files.size(file) <= 32);
                lines.addAll(Files.readAllLines(file));
            }
        }
        Set<String> expected = IntStream.range(0, count)
                .mapToObj(i -> "event-" + i).collect(Collectors.toSet());
        assertEquals(count, lines.size());
        assertEquals(expected, new HashSet<>(lines));
    }

    @Test
    void closeIsIdempotentAndInvalidTargetsOrPoliciesFailExplicitly() throws IOException {
        Path path = directory.resolve("close.log");
        RollingFileAppender rolling = appender(path, 100, 2, new MutableClock(NOW));
        rolling.close();
        assertDoesNotThrow(rolling::close);
        assertThrows(IllegalStateException.class, () -> rolling.append(event("closed")));
        assertThrows(IOException.class, () -> appender(directory, 100, 2, new MutableClock(NOW)));
        assertThrows(IllegalArgumentException.class,
                () -> new RollingFileConfiguration(0, Duration.ofMinutes(1), 2));
        assertThrows(IllegalArgumentException.class,
                () -> new RollingFileConfiguration(10, Duration.ofMillis(500), 2));
        assertThrows(IllegalArgumentException.class,
                () -> new RollingFileConfiguration(10, Duration.ZERO, 2));
        assertThrows(IllegalArgumentException.class,
                () -> new RollingFileConfiguration(10, Duration.ofMinutes(1), 0));
    }

    private static RollingFileAppender appender(Path path, long max, int archives, Clock clock)
            throws IOException {
        return new RollingFileAppender(path, LogEvent::message,
                new RollingFileConfiguration(max, Duration.ofMinutes(1), archives), clock);
    }

    private static Path archive(Path target, long sequence) {
        return target.resolveSibling(target.getFileName() + ".roll-"
                + String.format(Locale.ROOT, "%019d", sequence));
    }

    private static LogEvent event(String message) {
        return new LogEvent(Instant.EPOCH, LogLevel.INFO, "policy", "Policy", "caller",
                message, Map.of(), null);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) {
                throw new IllegalArgumentException("Only UTC is needed for this test");
            }
            return this;
        }
        @Override public Instant instant() { return now; }
    }
}
