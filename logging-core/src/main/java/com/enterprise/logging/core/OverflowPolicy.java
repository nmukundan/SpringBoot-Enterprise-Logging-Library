package com.enterprise.logging.core;

import com.enterprise.logging.api.LogLevel;

/** Policy applied when an enabled event encounters a full async queue. */
public enum OverflowPolicy {
    /** Drop the new event immediately, regardless of severity. */
    DROP_NEW,
    /** Wait for capacity up to the configured timeout; drop on timeout. */
    BLOCK_WITH_TIMEOUT,
    /** Drop TRACE/DEBUG/INFO immediately; wait for WARN/ERROR up to the timeout. */
    WAIT_FOR_WARN_ERROR;

    boolean waitsWhenFull(LogLevel level) {
        return switch (this) {
            case DROP_NEW -> false;
            case BLOCK_WITH_TIMEOUT -> true;
            case WAIT_FOR_WARN_ERROR -> level.isAtLeast(LogLevel.WARN);
        };
    }
}
