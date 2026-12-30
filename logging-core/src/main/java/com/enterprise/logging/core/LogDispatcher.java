package com.enterprise.logging.core;

import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.core.appender.CompositeAppender;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One consumer thread and one bounded queue per asynchronous runtime.
 * The admission lock coordinates queue changes, metrics and lifecycle.
 * Conditions let producers and the consumer wait without holding the lock.
 * Destination I/O is never performed while holding the admission lock.
 */
final class LogDispatcher {

    private static final AtomicLong WORKER_IDS = new AtomicLong();

    private final BlockingQueue<LogEvent> queue;
    private final CompositeAppender destinations;
    private final AsyncLoggingConfiguration configuration;
    private final ReentrantLock admissionLock = new ReentrantLock(true);
    private final Condition workAvailable = admissionLock.newCondition();
    private final Condition spaceAvailable = admissionLock.newCondition();
    private final Thread worker;

    // Queue metrics are guarded by admissionLock, including dispatch failures.
    private long enqueuedCount;
    private long fullQueueEncounterCount;
    private long droppedFullCount;
    private long timedOutCount;
    private long interruptedCount;
    private long rejectedAfterCloseCount;
    private long dispatchFailureCount;
    private long abandonedCount;
    private long successfulDispatchCount;
    private int inFlightCount;
    private int highWaterMark;
    private int waitingProducers;
    private volatile boolean accepting = true;
    private volatile boolean fatalBackgroundFailure;

    LogDispatcher(CompositeAppender destinations, AsyncLoggingConfiguration configuration) {
        this.destinations = Objects.requireNonNull(destinations, "destinations");
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        queue = new ArrayBlockingQueue<>(configuration.queueCapacity());

        worker = new Thread(null, this::consume,
                "enterprise-log-dispatcher-" + WORKER_IDS.incrementAndGet(), 0, false);
        worker.setDaemon(true);
        // Do not let the default uncaught handler print raw fatal error text.
        worker.setUncaughtExceptionHandler((ignoredThread, ignoredFailure) -> fatalBackgroundFailure = true);
        worker.start();
    }

    void enqueue(LogEvent event) {
        Objects.requireNonNull(event, "event");
        if (Thread.currentThread() == worker) {
            throw new IllegalStateException("Recursive dispatcher logging is not supported");
        }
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
                inFlightCount = 1;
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
                boolean succeeded = false;
                try {
                    destinations.append(event);
                    succeeded = true;
                } catch (RuntimeException failure) {
                    // Ordinary failures were isolated per destination by the composite.
                } finally {
                    // Also account for a fatal Error in flight, before it escapes
                    // and causes the outer finally to discard pending events.
                    admissionLock.lock();
                    try {
                        if (succeeded) {
                            successfulDispatchCount++;
                        } else {
                            dispatchFailureCount++;
                        }
                        inFlightCount = 0;
                    } finally {
                        admissionLock.unlock();
                    }
                    // This worker is owned by the runtime, not business code.
                    // Do not carry an interrupt from failed I/O into resource closure.
                    Thread.interrupted();
                }
            }
        } catch (Error fatal) {
            fatalBackgroundFailure = true;
            throw fatal;
        } finally {
            admissionLock.lock();
            try {
                accepting = false;
                abandonPending();
                workAvailable.signalAll();
                spaceAvailable.signalAll();
            } finally {
                admissionLock.unlock();
            }
            try {
                destinations.close();
            } catch (RuntimeException failure) {
                // Close failure counts are retained by the composite.
            }
        }
    }

    /** Called with the admission lock held. */
    private void abandonPending() {
        abandonedCount += queue.size();
        queue.clear();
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
                    dispatchFailureCount, abandonedCount, successfulDispatchCount, inFlightCount);
        } finally {
            admissionLock.unlock();
        }
    }

    ShutdownResult shutdown(long budgetNanos) {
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

        // No destination I/O, close, or join occurs under the admission lock.
        boolean terminated = ShutdownSupport.await(worker, budgetNanos);
        boolean timedOut = !terminated;
        admissionLock.lock();
        try {
            if (!terminated && worker.isAlive()) {
                // The first expired deadline drops only items still queued.
                // An in-flight item may be partially written; never count it as
                // abandoned or close its destination concurrently.
                abandonPending();
                // In-flight I/O is deliberately not interrupted: interruption
                // can itself invoke blocking channel cleanup or leave a partial write.
                // The owned daemon will close safely if the destination returns.
                workAvailable.signalAll();
                spaceAvailable.signalAll();
            }
            terminated = !worker.isAlive();
            return new ShutdownResult(terminated, timedOut, fatalBackgroundFailure, abandonedCount,
                    inFlightCount, destinations.getAppenderFailureCount(), destinations.getCloseFailureCount());
        } finally {
            admissionLock.unlock();
        }
    }
}
