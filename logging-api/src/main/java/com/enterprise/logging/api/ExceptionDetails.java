package com.enterprise.logging.api;

import java.util.List;
import java.util.Objects;

/**
 * Immutable exception snapshot, including stack frames, cause and suppressed
 * exceptions. No mutable Throwable or caller-owned list is retained.
 * The message may be null. Truncated indicates omitted diagnostic details.
 */
public record ExceptionDetails(String type, String message, List<String> stackTrace,
                               ExceptionDetails cause, List<ExceptionDetails> suppressed,
                               boolean truncated) {
    public ExceptionDetails {
        Objects.requireNonNull(type, "type");
        stackTrace = List.copyOf(stackTrace);
        suppressed = List.copyOf(suppressed);
    }

    /** Compatible with callers constructing type/message-only metadata. */
    public ExceptionDetails(String type, String message) {
        this(type, message, List.of(), null, List.of(), false);
    }
}
