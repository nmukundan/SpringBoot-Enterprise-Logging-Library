package com.enterprise.logging.core;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable configuration for an asynchronous runtime. The timeout applies
 * only to producers that encounter a full queue and are eligible to wait.
 */
public record AsyncLoggingConfiguration(
        int queueCapacity, OverflowPolicy overflowPolicy, Duration maxWait) {

    public AsyncLoggingConfiguration {
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("Queue capacity must be positive");
        }
        Objects.requireNonNull(overflowPolicy, "overflowPolicy");
        Objects.requireNonNull(maxWait, "maxWait");
        if (maxWait.isNegative()) {
            throw new IllegalArgumentException("maxWait must not be negative");
        }
        if (overflowPolicy == OverflowPolicy.DROP_NEW && !maxWait.isZero()) {
            throw new IllegalArgumentException("DROP_NEW requires zero maxWait");
        }
        if (overflowPolicy != OverflowPolicy.DROP_NEW && maxWait.isZero()) {
            throw new IllegalArgumentException("A waiting policy requires positive maxWait");
        }
        try {
            maxWait.toNanos(); // validate the Condition.awaitNanos input
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("maxWait is too large", overflow);
        }
    }

    public static AsyncLoggingConfiguration defaults() {
        return new AsyncLoggingConfiguration(10_000, OverflowPolicy.DROP_NEW, Duration.ZERO);
    }

    public static AsyncLoggingConfiguration dropNew(int capacity) {
        return new AsyncLoggingConfiguration(capacity, OverflowPolicy.DROP_NEW, Duration.ZERO);
    }
}
