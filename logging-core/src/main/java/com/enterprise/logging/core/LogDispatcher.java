package com.enterprise.logging.core;

import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.core.appender.CompositeAppender;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One consumer thread and one bounded queue per asynchronous runtime.
 *
 * This milestone uses a non-waiting offer and a fixed drop-new policy.
 * Configurable backpressure policies are introduced in Step 1.7. Orderly
 * close stops admission and drains accepted events before closing the sink.
 */
final class LogDispatcher implements AutoCloseable {

    private static final AtomicLong WORKER_IDS = new AtomicLong();
    private static final long POLL_MILLIS = 100;

    private final BlockingQueue<LogEvent> queue;
    private final CompositeAppender destinations;
    private final Object admissionLock = new Object();
    private final Thread worker;
    private final AtomicLong enqueuedCount = new AtomicLong();
    private final AtomicLong droppedFullCount = new AtomicLong();
    private final AtomicLong rejectedAfterCloseCount = new AtomicLong();
    private final AtomicLong dispatchFailureCount = new AtomicLong();
    private final AtomicLong abandonedCount = new AtomicLong();
    private final AtomicBoolean closeFailureReported = new AtomicBoolean();
    private volatile boolean accepting = true;
    private volatile boolean closeFailed;

    LogDispatcher(CompositeAppender destinations, int capacity) {
        this.destinations = Objects.requireNonNull(destinations, "destinations");
        queue = new ArrayBlockingQueue<>(capacity);

        // Do not inherit arbitrary inheritable thread-local state from startup.
        worker = new Thread(null, this::consume,
                "enterprise-log-dispatcher-" + WORKER_IDS.incrementAndGet(), 0, false);
        worker.setDaemon(true);
        worker.start();
    }

    void enqueue(LogEvent event) {
        Objects.requireNonNull(event, "event");
        // The short admission critical section prevents enqueue-after-stop
        // races. No formatting, destination I/O, or wait for free queue space.
        synchronized (admissionLock) {
            if (!accepting) {
                rejectedAfterCloseCount.incrementAndGet();
            } else if (queue.offer(event)) {
                enqueuedCount.incrementAndGet();
            } else {
                droppedFullCount.incrementAndGet();
            }
        }
    }

    private void consume() {
        try {
            // No new events can be admitted once accepting becomes false.
            // Continue consuming until all accepted events have been attempted.
            while (accepting || !queue.isEmpty()) {
                LogEvent event;
                try {
                    event = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    // This owned worker is stopped by the admission flag, not
                    // interruption; an incidental interrupt must not drop logs.
                    continue;
                }
                if (event == null) {
                    continue;
                }

                try {
                    destinations.append(event);
                } catch (RuntimeException failure) {
                    // CompositeAppender already counts each failed destination
                    // and attempts the other destinations. Keep consuming.
                    dispatchFailureCount.incrementAndGet();
                }
            }
        } finally {
            synchronized (admissionLock) {
                accepting = false;
                // Normally empty. A fatal worker failure can abandon queued
                // records; release their references without retrying blindly.
                abandonedCount.addAndGet(queue.size());
                queue.clear();
            }
            try {
                destinations.close();
            } catch (RuntimeException failure) {
                closeFailed = true;
            }
        }
    }

    boolean isClosed() {
        return !accepting;
    }

    long getEnqueuedCount() {
        return enqueuedCount.get();
    }

    long getDroppedFullCount() {
        return droppedFullCount.get();
    }

    long getRejectedAfterCloseCount() {
        return rejectedAfterCloseCount.get();
    }

    long getDispatchFailureCount() {
        return dispatchFailureCount.get();
    }

    long getAbandonedCount() {
        return abandonedCount.get();
    }

    @Override
    public void close() {
        if (Thread.currentThread() == worker) {
            throw new IllegalStateException("Logging dispatcher cannot close itself");
        }
        synchronized (admissionLock) {
            accepting = false;
        }

        // Join outside the admission lock so callers can promptly be rejected.
        // Preserve an interrupted caller's status without abandoning the drain.
        // A blocked sink can make this wait indefinitely until Step 1.10 adds
        // bounded shutdown behavior.
        boolean interrupted = false;
        try {
            while (worker.isAlive()) {
                try {
                    worker.join();
                } catch (InterruptedException interruption) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (closeFailed && closeFailureReported.compareAndSet(false, true)) {
            throw new IllegalStateException("One or more appenders failed to close");
        }
    }
}
