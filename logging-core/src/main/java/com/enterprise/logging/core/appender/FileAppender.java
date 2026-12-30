package com.enterprise.logging.core.appender;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogFormatter;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * Appends UTF-8 records to a single file. One appender instance should own
 * a given file within a service process; separate instances/processes are
 * not coordinated. Rotation and managed lifecycle are later milestones.
 */
public final class FileAppender implements Appender {

    private final BufferedWriter writer;
    private final LogFormatter formatter;
    private boolean closed;

    public FileAppender(Path path, LogFormatter formatter) throws IOException {
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        Path target = Objects.requireNonNull(path, "path").toAbsolutePath();
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        writer = Files.newBufferedWriter(target, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    @Override
    public synchronized void append(LogEvent event) {
        if (closed) {
            throw new IllegalStateException("File appender is closed");
        }
        String line = formatter.format(event);
        try {
            writer.write(line);
            writer.write('\n');
            // Simple milestone behavior: make each line visible promptly.
            // Flush is not fsync and does not guarantee crash durability.
            writer.flush();
        } catch (IOException failure) {
            throw new UncheckedIOException("File log write failed", failure);
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            writer.close();
        } catch (IOException failure) {
            throw new UncheckedIOException("File log close failed", failure);
        }
    }
}
