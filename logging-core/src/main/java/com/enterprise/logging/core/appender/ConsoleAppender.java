package com.enterprise.logging.core.appender;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogFormatter;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.Objects;

/**
 * Writes one formatted event per line to a caller-owned PrintStream.
 * Does not close System.out or any other supplied stream.
 */
public final class ConsoleAppender implements Appender {

    private final PrintStream output;
    private final LogFormatter formatter;

    public ConsoleAppender(LogFormatter formatter) {
        this(System.out, formatter);
    }

    public ConsoleAppender(PrintStream output, LogFormatter formatter) {
        this.output = Objects.requireNonNull(output, "output");
        this.formatter = Objects.requireNonNull(formatter, "formatter");
    }

    @Override
    public void append(LogEvent event) {
        String line = formatter.format(event);
        synchronized (output) {
            output.println(line);
            // PrintStream normally records I/O errors internally instead of throwing.
            if (output.checkError()) {
                throw new UncheckedIOException(new IOException("Console log write failed"));
            }
        }
    }
}
