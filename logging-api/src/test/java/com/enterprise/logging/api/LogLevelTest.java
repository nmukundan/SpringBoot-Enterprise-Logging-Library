package com.enterprise.logging.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LogLevelTest {

    @Test
    void severityThresholdMatchesEveryLevelPair() {
        LogLevel[] levels = {LogLevel.TRACE, LogLevel.DEBUG, LogLevel.INFO,
                LogLevel.WARN, LogLevel.ERROR};
        for (int event = 0; event < levels.length; event++) {
            for (int threshold = 0; threshold < levels.length; threshold++) {
                assertEquals(event >= threshold, levels[event].isAtLeast(levels[threshold]));
            }
        }
    }

    @Test
    void rejectsNullThreshold() {
        assertThrows(NullPointerException.class, () -> LogLevel.INFO.isAtLeast(null));
    }
}
