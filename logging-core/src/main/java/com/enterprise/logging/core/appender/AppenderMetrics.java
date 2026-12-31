package com.enterprise.logging.core.appender;

/**
 * Safe, index-based destination counters. No path, class name, exception text
 * or event data is exported. During concurrent activity counters are sampled
 * independently; the final snapshot after termination is stable.
 */
public record AppenderMetrics(int destinationIndex, long appendAttempts, long appendSuccesses,
                              long appendFailures, long closeAttempts, long closeFailures) {}
