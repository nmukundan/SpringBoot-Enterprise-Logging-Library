package com.enterprise.logging.core;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Monotonic waiting budget, independent of wall-clock adjustments. */
final class ShutdownSupport {
    private ShutdownSupport() {}

    static long validate(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("Shutdown timeout must not be negative");
        }
        try {
            return timeout.toNanos();
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Shutdown timeout is too large", overflow);
        }
    }

    static boolean await(Thread thread, long budgetNanos) {
        long start = System.nanoTime();
        boolean interrupted = false;
        try {
            while (thread.isAlive()) {
                long remaining = budgetNanos - (System.nanoTime() - start);
                if (remaining <= 0) {
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedJoin(thread, remaining);
                } catch (InterruptedException interruption) {
                    // Do not reset the wait deadline on interruption.
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
