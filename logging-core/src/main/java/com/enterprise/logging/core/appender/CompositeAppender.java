package com.enterprise.logging.core.appender;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.LogEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Delivers each event to all configured destinations in list order.
 * A successful constructor transfers exclusive lifecycle ownership. Children
 * must be thread-safe and must not recursively log or call lifecycle methods.
 */
public final class CompositeAppender implements Appender {

    private static final class Counters {
        final AtomicLong attempts = new AtomicLong();
        final AtomicLong successes = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
        final AtomicLong closes = new AtomicLong();
        final AtomicLong closeFailures = new AtomicLong();
    }

    private final List<Appender> appenders;
    private final List<Counters> counters;
    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock(true);
    private final AtomicLong appenderFailureCount = new AtomicLong();
    private final AtomicLong closeFailureCount = new AtomicLong();
    private final AtomicLong rejectedAfterCloseCount = new AtomicLong();
    private final AtomicLong inFlightCount = new AtomicLong();
    private volatile boolean accepting = true;
    // Guarded by the write lock: only one attempt to close children.
    private boolean resourcesCloseStarted;

    public CompositeAppender(List<? extends Appender> appenders) {
        this.appenders = List.copyOf(Objects.requireNonNull(appenders, "appenders"));
        if (this.appenders.isEmpty()) {
            throw new IllegalArgumentException("At least one appender is required");
        }
        Set<Appender> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Counters> local = new ArrayList<>();
        for (Appender appender : this.appenders) {
            if (!distinct.add(appender)) {
                throw new IllegalArgumentException("Duplicate appender instance");
            }
            local.add(new Counters());
        }
        counters = List.copyOf(local);
    }

    @Override
    public void append(LogEvent event) {
        Objects.requireNonNull(event, "event");
        if (isDispatchingOnCurrentThread()) {
            throw new IllegalStateException("Recursive appender dispatch is not supported");
        }
        // Only close takes the write lock, and it stops acceptance first.
        // A late writer must not block behind a stalled resource-close call.
        if (!accepting || !lifecycleLock.readLock().tryLock()) {
            rejectClosed();
        }
        try {
            if (!accepting) {
                rejectClosed();
            }
            inFlightCount.incrementAndGet();
            try {
                boolean failed = false;
                for (int i = 0; i < appenders.size(); i++) {
                    Counters metric = counters.get(i);
                    metric.attempts.incrementAndGet();
                    try {
                        appenders.get(i).append(event);
                        metric.successes.incrementAndGet();
                    } catch (RuntimeException failure) {
                        metric.failures.incrementAndGet();
                        appenderFailureCount.incrementAndGet();
                        failed = true;
                        // Try remaining destinations without exposing raw diagnostics.
                    } catch (Error fatal) {
                        metric.failures.incrementAndGet();
                        appenderFailureCount.incrementAndGet();
                        throw fatal; // Do not pretend the JVM can recover from fatal errors.
                    }
                }
                if (failed) {
                    throw new IllegalStateException("One or more appenders failed");
                }
            } finally {
                inFlightCount.decrementAndGet();
            }
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private void rejectClosed() {
        rejectedAfterCloseCount.incrementAndGet();
        throw new IllegalStateException("Logging runtime is closed");
    }

    /** Close admission now; accepted appends may still be running. */
    public void stopAccepting() {
        accepting = false;
    }

    public boolean isDispatchingOnCurrentThread() {
        return lifecycleLock.getReadHoldCount() > 0;
    }

    @Override
    public void close() {
        if (isDispatchingOnCurrentThread() || lifecycleLock.isWriteLockedByCurrentThread()) {
            throw new IllegalStateException("Appender cannot close its own composite");
        }
        stopAccepting();
        // Exclusive lock waits for accepted synchronous dispatches to finish;
        // the managed runtime runs this on a daemon closer when in sync mode.
        lifecycleLock.writeLock().lock();
        try {
            if (resourcesCloseStarted) {
                return;
            }
            resourcesCloseStarted = true;
            boolean failed = false;
            for (int i = 0; i < appenders.size(); i++) {
                Counters metric = counters.get(i);
                metric.closes.incrementAndGet();
                try {
                    appenders.get(i).close();
                } catch (RuntimeException failure) {
                    metric.closeFailures.incrementAndGet();
                    closeFailureCount.incrementAndGet();
                    failed = true;
                } catch (Error fatal) {
                    metric.closeFailures.incrementAndGet();
                    closeFailureCount.incrementAndGet();
                    throw fatal;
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
        return !accepting;
    }

    public long getInFlightCount() {
        return inFlightCount.get();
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

    public List<AppenderMetrics> getAppenderMetrics() {
        List<AppenderMetrics> snapshots = new ArrayList<>(counters.size());
        for (int i = 0; i < counters.size(); i++) {
            Counters metric = counters.get(i);
            snapshots.add(new AppenderMetrics(i, metric.attempts.get(), metric.successes.get(),
                    metric.failures.get(), metric.closes.get(), metric.closeFailures.get()));
        }
        return List.copyOf(snapshots);
    }
}
