package com.enterprise.logging.core.appender;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogLevel;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CompositeAppenderTest {

    private static final LogEvent EVENT = new LogEvent(Instant.EPOCH, LogLevel.INFO,
            "policy-service", "PolicyService", "main", "Created", Map.of(), null);

    @Test
    void validatesNonemptyListAndRejectsDuplicateInstances() {
        Appender appender = event -> {};
        assertThrows(NullPointerException.class, () -> new CompositeAppender(null));
        assertThrows(IllegalArgumentException.class, () -> new CompositeAppender(List.of()));
        assertThrows(NullPointerException.class,
                () -> new CompositeAppender(Arrays.asList(appender, null)));
        assertThrows(IllegalArgumentException.class,
                () -> new CompositeAppender(List.of(appender, appender)));
    }

    @Test
    void snapshotsDestinationListAndDeliversSameEventInListOrder() {
        ConcurrentLinkedQueue<String> calls = new ConcurrentLinkedQueue<>();
        List<Appender> children = new ArrayList<>();
        children.add(event -> {
            assertSame(EVENT, event);
            calls.add("first");
        });
        children.add(event -> {
            assertSame(EVENT, event);
            calls.add("second");
        });

        try (CompositeAppender composite = new CompositeAppender(children)) {
            children.clear();
            composite.append(EVENT);
            assertEquals(List.of("first", "second"), List.copyOf(calls));
            assertEquals(0, composite.getAppenderFailureCount());
        }
    }

    @Test
    void attemptsAllDestinationsAndReportsOnlySanitizedFailureSummary() {
        AtomicInteger delivered = new AtomicInteger();
        Appender failing = event -> { throw new IllegalStateException("sensitive diagnostic"); };
        Appender healthy = event -> { delivered.incrementAndGet(); };

        try (CompositeAppender composite = new CompositeAppender(List.of(failing, healthy))) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> composite.append(EVENT));

            assertEquals("One or more appenders failed", failure.getMessage());
            assertNull(failure.getCause());
            assertEquals(1, delivered.get());
            assertEquals(1, composite.getAppenderFailureCount());
        }
    }

    @Test
    void attemptsAllClosuresAndDoesNotRepeatThemEvenWhenAChildFails() {
        AtomicInteger firstCloses = new AtomicInteger();
        AtomicInteger secondCloses = new AtomicInteger();
        Appender failing = new Appender() {
            @Override public void append(LogEvent event) {}
            @Override public void close() {
                firstCloses.incrementAndGet();
                throw new IllegalStateException("sensitive diagnostic");
            }
        };
        Appender healthy = new Appender() {
            @Override public void append(LogEvent event) {}
            @Override public void close() {
                secondCloses.incrementAndGet();
            }
        };

        CompositeAppender composite = new CompositeAppender(List.of(failing, healthy));
        IllegalStateException failure = assertThrows(IllegalStateException.class, composite::close);

        assertEquals("One or more appenders failed to close", failure.getMessage());
        assertTrue(composite.isClosed());
        assertEquals(1, composite.getCloseFailureCount());
        assertDoesNotThrow(composite::close);
        assertEquals(1, firstCloses.get());
        assertEquals(1, secondCloses.get());
    }

    @Test
    void rejectsAndCountsAppendAfterClosureWithoutInvokingChildren() {
        AtomicInteger delivered = new AtomicInteger();
        CompositeAppender composite = new CompositeAppender(
                List.of(event -> delivered.incrementAndGet()));

        composite.close();

        assertThrows(IllegalStateException.class, () -> composite.append(EVENT));
        assertEquals(0, delivered.get());
        assertEquals(1, composite.getRejectedAfterCloseCount());
        assertEquals(0, composite.getAppenderFailureCount());
    }
}
