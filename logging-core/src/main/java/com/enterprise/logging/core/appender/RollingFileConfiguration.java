package com.enterprise.logging.core.appender;

import java.time.Duration;
import java.util.Objects;

/** Size and UTC processing-time rotation with count-based archive retention. */
public record RollingFileConfiguration(long maxFileBytes, Duration rotationInterval, int maxArchives) {
    public RollingFileConfiguration {
        Objects.requireNonNull(rotationInterval, "rotationInterval");
        if (maxFileBytes <= 0) {
            throw new IllegalArgumentException("maxFileBytes must be positive");
        }
        if (rotationInterval.isZero() || rotationInterval.isNegative()
                || rotationInterval.getNano() != 0
                || rotationInterval.compareTo(Duration.ofDays(365)) > 0) {
            throw new IllegalArgumentException("rotationInterval must be whole seconds, from 1 second to 365 days");
        }
        if (maxArchives < 1 || maxArchives > 1000) {
            throw new IllegalArgumentException("maxArchives must be between 1 and 1000");
        }
    }

    public static RollingFileConfiguration defaults() {
        return new RollingFileConfiguration(10 * 1024 * 1024L, Duration.ofDays(1), 5);
    }
}
