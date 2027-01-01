package com.enterprise.logging.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PerformanceDemoTest {

    @Test
    void calculatesNearestRankPercentilesAndValidatesWorkloadLimits() {
        long[] sorted = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        assertEquals(5, PerformanceDemo.percentile(sorted, 50));
        assertEquals(10, PerformanceDemo.percentile(sorted, 95));
        assertEquals(10, PerformanceDemo.percentile(sorted, 99));
        assertThrows(IllegalArgumentException.class, () -> PerformanceDemo.percentile(sorted, 0));
        assertThrows(IllegalArgumentException.class, () -> PerformanceDemo.percentile(new long[0], 95));
        assertThrows(IllegalArgumentException.class, () -> new PerformanceDemo.Settings(0, 10, 1));
        assertThrows(IllegalArgumentException.class, () -> new PerformanceDemo.Settings(32, 10_000, 1));
        assertThrows(IllegalArgumentException.class, () -> new PerformanceDemo.Settings(2, 10, 9));
    }

    @Test
    void exercisesAllBenchmarkModesAndChecksAccountingNotTimingTargets() throws Exception {
        var settings = new PerformanceDemo.Settings(2, 64, 1);
        for (PerformanceDemo.Scenario scenario : PerformanceDemo.Scenario.values()) {
            var result = PerformanceDemo.run(scenario, settings, 1);
            assertEquals(128, result.attempts());
            assertEquals(result.attempts(), result.filtered() + result.accepted() + result.dropped());
            assertEquals(result.accepted(), result.delivered());
            assertEquals(0, result.dispatchFailures());
            assertTrue(result.p50Nanos() <= result.p95Nanos());
            assertTrue(result.p95Nanos() <= result.p99Nanos());
            assertTrue(result.attemptRate() > 0);
            assertEquals(19, result.csv().split(",").length);
            if (scenario == PerformanceDemo.Scenario.FILTERED) {
                assertEquals(128, result.filtered());
                assertEquals(0, result.formattedChars());
            } else {
                assertTrue(result.delivered() > 0);
                assertTrue(result.formattedChars() > 0);
            }
        }
    }
}
