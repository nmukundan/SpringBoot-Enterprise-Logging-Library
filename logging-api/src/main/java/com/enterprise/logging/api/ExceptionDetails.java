package com.enterprise.logging.api;

import java.util.Objects;

/**
 * Immutable exception metadata. Full stack-trace snapshots and redaction are
 * intentionally deferred until the exception-logging milestone.
 * The message may be null because Throwable permits a null message.
 */
public record ExceptionDetails(String type, String message) {
    public ExceptionDetails {
        Objects.requireNonNull(type, "type");
    }
}
