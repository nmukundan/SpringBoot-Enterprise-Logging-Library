package com.enterprise.logging.core.appender;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogFormatter;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * One owner per active file and its reserved .roll-<19 digits> archive names.
 * Rotation, retention and writes are serialized on this appender's monitor.
 * Time rotation is evaluated on writes, not on a timer or producer timestamp.
 */
public final class RollingFileAppender implements Appender {
    private record Archive(long sequence, Path path) {}

    private final Path target;
    private final String archivePrefix;
    private final LogFormatter formatter;
    private final RollingFileConfiguration configuration;
    private final Clock clock;

    private OutputStream output;
    private long bytes;
    private long activeBucket;
    private boolean cleanupPending = true;
    private boolean closed;

    public RollingFileAppender(Path path, LogFormatter formatter, RollingFileConfiguration configuration)
            throws IOException {
        this(path, formatter, configuration, Clock.systemUTC());
    }

    // Inject a clock for deterministic rotation tests.
    RollingFileAppender(Path path, LogFormatter formatter, RollingFileConfiguration configuration,
                        Clock clock) throws IOException {
        this.target = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        if (target.getParent() == null || target.getFileName() == null) {
            throw new IllegalArgumentException("A file path is required");
        }
        this.archivePrefix = target.getFileName() + ".roll-";
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.clock = Objects.requireNonNull(clock, "clock");
        Files.createDirectories(target.getParent());
        // Validate/reopen the active file before pruning existing archives.
        open();
        try {
            pruneArchives();
        } catch (IOException | RuntimeException failure) {
            try {
                closeOutput();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    @Override
    public synchronized void append(LogEvent event) {
        if (closed) {
            throw new IllegalStateException("Rolling file appender is closed");
        }
        String line = Objects.requireNonNull(formatter.format(event), "formatted line");
        byte[] record = (line + "\n").getBytes(StandardCharsets.UTF_8);
        // A single oversized record would defeat the file size limit.
        // Reject it before rotating; composite appender isolates/counts this failure.
        if (record.length > configuration.maxFileBytes()) {
            throw new IllegalArgumentException("Log record exceeds configured file size limit");
        }
        try {
            if (output == null) {
                open();
            }
            if (cleanupPending) {
                pruneArchives();
            }
            long nowBucket = bucket(clock.instant());
            boolean sizeExceeded = bytes > configuration.maxFileBytes() - record.length;
            boolean timeElapsed = nowBucket > activeBucket;
            if (bytes > 0 && (sizeExceeded || timeElapsed)) {
                rotate();
                open();
            }
            if (bytes == 0) {
                activeBucket = nowBucket;
            }
            output.write(record);
            output.flush();
            bytes += record.length;
        } catch (IOException failure) {
            // The exact number of bytes written may be unknown on an I/O error.
            // Reopen and re-read the file size at the next attempt; no retry here.
            try {
                closeOutput();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw new UncheckedIOException("Rolling file log write failed", failure);
        }
    }

    private long bucket(Instant time) {
        return Math.floorDiv(time.getEpochSecond(), configuration.rotationInterval().getSeconds());
    }

    private void open() throws IOException {
        // No symlink targets or special files. Use a dedicated, trusted directory.
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Rolling file target must be a regular file");
        }
        OutputStream opened = Files.newOutputStream(target, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
        try {
            bytes = Files.size(target);
            // On restart an existing file's last modified time is a practical
            // approximation of its last write bucket; no hidden state file.
            activeBucket = bytes == 0 ? bucket(clock.instant())
                    : bucket(Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toInstant());
            output = opened;
        } catch (IOException | RuntimeException failure) {
            try {
                opened.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private void rotate() throws IOException {
        List<Archive> archives = archives();
        long next = archives.isEmpty() ? 1 : archives.get(archives.size() - 1).sequence() + 1;
        if (next <= 0) {
            throw new IOException("Rolling archive sequence exhausted");
        }
        Path archive = target.resolveSibling(archivePrefix + String.format(Locale.ROOT, "%019d", next));
        closeOutput(); // Windows also requires the active file handle to be closed.
        Files.move(target, archive); // Never replace an existing archive.
        cleanupPending = true;
        pruneArchives();
    }

    private List<Archive> archives() throws IOException {
        List<Archive> result = new ArrayList<>();
        try (var entries = Files.newDirectoryStream(target.getParent())) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!name.startsWith(archivePrefix)) {
                    continue;
                }
                String suffix = name.substring(archivePrefix.length());
                if (suffix.length() != 19 || !suffix.chars().allMatch(ch -> ch >= '0' && ch <= '9')
                        || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                try {
                    long sequence = Long.parseLong(suffix);
                    if (sequence > 0) {
                        result.add(new Archive(sequence, entry));
                    }
                } catch (NumberFormatException ignored) {
                    // Not a valid reserved sequence; leave unrelated files alone.
                }
            }
        } catch (java.nio.file.DirectoryIteratorException failure) {
            throw failure.getCause();
        }
        result.sort(Comparator.comparingLong(Archive::sequence));
        return result;
    }

    private void pruneArchives() throws IOException {
        List<Archive> archives = archives();
        int remove = archives.size() - configuration.maxArchives();
        for (int i = 0; i < remove; i++) {
            Files.delete(archives.get(i).path());
        }
        cleanupPending = false;
    }

    private void closeOutput() throws IOException {
        if (output != null) {
            OutputStream old = output;
            output = null;
            old.close();
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            closeOutput();
        } catch (IOException failure) {
            throw new UncheckedIOException("Rolling file log close failed", failure);
        }
    }
}
