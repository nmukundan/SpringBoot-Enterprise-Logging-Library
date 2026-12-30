package com.enterprise.logging.core;

/**
 * Point-in-time snapshot of queue health and admission outcomes. Queue depth
 * excludes any event currently being processed by the consumer.
 */
public record AsyncQueueMetrics(
        int queueCapacity,
        int queueDepth,
        int highWaterMark,
        int waitingProducers,
        long enqueuedCount,
        long fullQueueEncounterCount,
        long droppedFullCount,
        long timedOutCount,
        long interruptedCount,
        long rejectedAfterCloseCount,
        long dispatchFailureCount,
        long abandonedCount) {

    public int remainingCapacity() {
        return queueCapacity - queueDepth;
    }

    /** Fraction from 0.0 to 1.0; synchronous mode reports zero. */
    public double utilization() {
        return queueCapacity == 0 ? 0.0 : (double) queueDepth / queueCapacity;
    }

    static AsyncQueueMetrics notApplicable() {
        return new AsyncQueueMetrics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }
}
