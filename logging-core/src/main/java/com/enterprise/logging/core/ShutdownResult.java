package com.enterprise.logging.core;

/**
 * Point-in-time outcome of a shutdown attempt, not a durability guarantee.
 * A timed-out caller returns even if an owned daemon or an in-flight
 * synchronous application thread cannot be stopped safely.
 */
public record ShutdownResult(boolean terminated, boolean timedOut, boolean fatalBackgroundFailure,
                             long abandonedCount, long inFlightCount,
                             long appenderFailureCount, long closeFailureCount) {

    /** Historical append failures are reported separately from shutdown success. */
    public boolean completedSuccessfully() {
        return terminated && !timedOut && !fatalBackgroundFailure && abandonedCount == 0
                && inFlightCount == 0 && closeFailureCount == 0;
    }
}
