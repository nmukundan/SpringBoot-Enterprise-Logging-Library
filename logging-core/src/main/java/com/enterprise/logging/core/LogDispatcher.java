package com.enterprise.logging.core;

import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.core.appender.CompositeAppender;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One consumer thread and one bounded queue per asynchronous runtime.
 * The admission lock coordinates queue changes, metrics and lifecycle.
 * Conditions let producers and the consumer wait without holding the lock.
 * Destination I/O is never performed while holding the admission lock.
 */
final class LogDispatcher implements AutoCloseable {

    private static final AtomicLong WORKER_IDS = new AtomicLong();

    private final BlockingQueue<LogEvent> queue;
    private final CompositeAppender destinations;
    private final AsyncLoggingConfiguration configuration;
    private final ReentrantLock admissionLock = new ReentrantLock(true);
    private final Condition workAvailable = admissionLock.newCondition();
    private final Condition spaceAvailable = admissionLock.newCondition();
    private final Thread worker;
    private final AtomicBoolean closeFailureReported = new AtomicBoolean();

    // Queue metrics are guarded by admissionLock, including dispatch failures.
    private long enqueuedCount;
    private long fullQueueEncounterCount;
    private long droppedFullCount;
    private long timedOutCount;
    private long interruptedCount;
    private long rejectedAfterCloseCount;
    private long dispatchFailureCount;
    private long abandonedCount;
    private int highWaterMark;
    private int waitingProducers;
    private volatile boolean accepting = true;
    private volatile boolean closeFailed;

    LogDispatcher(CompositeAppender destinations, AsyncLoggingConfiguration configuration) {
        this.destinations = Objects.requireNonNull(destinations, "destinations");
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        queue = new ArrayBlockingQueue<>(configuration.queueCapacity());

        worker = new Thread(null, this::consume,
                "enterprise-log-dispatcher-" + WORKER_IDS.incrementAndGet(), 0, false);
        worker.setDaemon(true);
        worker.start();
    }

    void enqueue(LogEvent event) {
        Objects.requireNonNull(event, "event");
        admissionLock.lock();
        try {
            if (!accepting) {
                rejectedAfterCloseCount++;
                return;
            }
            if (offer(event)) {
                return;
            }

            fullQueueEncounterCount++;
            if (!configuration.overflowPolicy().waitsWhenFull(event.level())) {
                droppedFullCount++;
                return;
            }

            // A waiting producer does not hold the gate, so the consumer can
            // remove events and close can stop admission and wake all waiters.
            long remaining = configuration.maxWait().toNanos();
            waitingProducers++;
            try {
                while (true) {
                    if (!accepting) {
                        rejectedAfterCloseCount++;
                        return;
                    }
                    if (remaining <= 0) {
                        timedOutCount++;
                        droppedFullCount++;
                        return;
                    }
                    try {
                        remaining = spaceAvailable.awaitNanos(remaining);
                    } catch (InterruptedException interrupted) {
                        interruptedCount++;
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (!accepting) {
                        rejectedAfterCloseCount++;
                        return;
                    }
                    // Re-check both lifecycle and deadline after waking, then
                    // try capacity. Loop handles spurious/competing wakeups.
                    if (remaining > 0 && offer(event)) {
                        return;
                    }
                }
            } finally {
                waitingProducers--;
            }
        } finally {
            admissionLock.unlock();
        }
    }

    /** Called with admissionLock held. Records a successful admission. */
    private boolean offer(LogEvent event) {
        if (!queue.offer(event)) {
            return false;
        }
        enqueuedCount++;
        highWaterMark = Math.max(highWaterMark, queue.size());
        workAvailable.signal();
        return true;
    }

    /** Returns null only when admission is stopped and pending work is drained. */
    private LogEvent nextEvent() {
        admissionLock.lock();
        try {
            while (accepting && queue.isEmpty()) {
                try {
                    workAvailable.await();
                } catch (InterruptedException ignored) {
                    // The owned consumer stops via the lifecycle flag, not an
                    // incidental interrupt. Continue checking the predicate.
                }
            }
            LogEvent event = queue.poll();
            if (event != null) {
                // Wake all eligible producers: one may time out or be
                // interrupted; they must compete and re-check capacity.
                spaceAvailable.signalAll();
            }
            return event;
        } finally {
            admissionLock.unlock();
        }
    }

    private void consume() {
        try {
            LogEvent event;
            while ((event = nextEvent()) != null) {
                try {
                    destinations.append(event);
                } catch (RuntimeException failure) {
                    admissionLock.lock();
                    try {
                        dispatchFailureCount++;
                    } finally {
                        admissionLock.unlock();
                    }
                }
            }
        } finally {
            admissionLock.lock();
            try {
                accepting = false;
                // Normally empty. Release pending records after a fatal exit.
                abandonedCount += queue.size();
                queue.clear();
                workAvailable.signalAll();
                spaceAvailable.signalAll();
            } finally {
                admissionLock.unlock();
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

    AsyncQueueMetrics metrics() {
        admissionLock.lock();
        try {
            return new AsyncQueueMetrics(configuration.queueCapacity(), queue.size(),
                    highWaterMark, waitingProducers, enqueuedCount, fullQueueEncounterCount,
                    droppedFullCount, timedOutCount, interruptedCount, rejectedAfterCloseCount,
                    dispatchFailureCount, abandonedCount);
        } finally {
            admissionLock.unlock();
        }
    }

    @Override
    public void close() {
        if (Thread.currentThread() == worker) {
            throw new IllegalStateException("Logging dispatcher cannot close itself");
        }
        admissionLock.lock();
        try {
            accepting = false;
            workAvailable.signalAll();
            spaceAvailable.signalAll();
        } finally {
            admissionLock.unlock();
        }

        // Wait outside the gate for the consumer to drain and close children.
        // A stalled destination can still delay close until Step 1.10.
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
