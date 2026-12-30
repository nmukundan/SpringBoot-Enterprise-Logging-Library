package com.enterprise.logging.core.appender;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Delivers each event to all configured destinations in list order.
 *
 * A successful constructor transfers exclusive lifecycle ownership of the
 * child appenders to this composite. Children must be thread-safe and
 * must not re-enter the composite or its lifecycle methods.
 */
public final class CompositeAppender implements Appender {

    private final List<Appender> appenders;
    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock(true);
    private final AtomicLong appenderFailureCount = new AtomicLong();
    private final AtomicLong closeFailureCount = new AtomicLong();
    private final AtomicLong rejectedAfterCloseCount = new AtomicLong();
    private volatile boolean closed;

    public CompositeAppender(List<? extends Appender> appenders) {
        this.appenders = List.copyOf(Objects.requireNonNull(appenders, "appenders"));
        if (this.appenders.isEmpty()) {
            throw new IllegalArgumentException("At least one appender is required");
        }

        // Repeating the same instance would duplicate writes and close it twice.
        Set<Appender> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Appender appender : this.appenders) {
            if (!distinct.add(appender)) {
                throw new IllegalArgumentException("Duplicate appender instance");
            }
        }
    }

    @Override
    public void append(LogEvent event) {
        Objects.requireNonNull(event, "event");
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                rejectedAfterCloseCount.incrementAndGet();
                throw new IllegalStateException("Logging runtime is closed");
            }

            boolean failed = false;
            for (Appender appender : appenders) {
                try {
                    appender.append(event);
                } catch (RuntimeException failure) {
                    appenderFailureCount.incrementAndGet();
                    failed = true;
                    // Try the remaining destinations without logging the failure
                    // recursively or exposing potentially sensitive exception text.
                }
            }

            if (failed) {
                // Existing SynchronousLogger counts one failed sink call per
                // affected event, while this composite counts each failed destination.
                throw new IllegalStateException("One or more appenders failed");
            }
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    @Override
    public void close() {
        // Exclusive lock waits for in-flight synchronous dispatch to finish.
        lifecycleLock.writeLock().lock();
        try {
            if (closed) {
                return;
            }
            closed = true;

            boolean failed = false;
            for (Appender appender : appenders) {
                try {
                    appender.close();
                } catch (RuntimeException failure) {
                    closeFailureCount.incrementAndGet();
                    failed = true;
                }
            }
            if (failed) {
                throw new IllegalStateException("One or more appenders failed to close");
            }
        } finally {
            lifecycleLock.writeLock().unlock();
        }
    }

    public boolean isClosed() {
        return closed;
    }

    public long getAppenderFailureCount() {
        return appenderFailureCount.get();
    }

    public long getCloseFailureCount() {
        return closeFailureCount.get();
    }

    public long getRejectedAfterCloseCount() {
        return rejectedAfterCloseCount.get();
    }
}
