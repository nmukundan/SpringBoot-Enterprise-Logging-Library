package com.enterprise.logging.core;

import com.enterprise.logging.core.appender.CompositeAppender;

import java.util.concurrent.atomic.AtomicLong;

/** One daemon resource closer; never interrupt a synchronous business thread. */
final class SynchronousShutdown {
    private static final AtomicLong IDS = new AtomicLong();
    private final CompositeAppender destinations;
    private volatile Thread closer;
    private volatile boolean fatalBackgroundFailure;

    SynchronousShutdown(CompositeAppender destinations) {
        this.destinations = destinations;
    }

    ShutdownResult shutdown(long budgetNanos) {
        if (destinations.isDispatchingOnCurrentThread() || Thread.currentThread() == closer) {
            throw new IllegalStateException("Appender cannot shut down its own logging runtime");
        }
        Thread thread = startOnce();
        boolean withinBudget = ShutdownSupport.await(thread, budgetNanos);
        return new ShutdownResult(!thread.isAlive(), !withinBudget, fatalBackgroundFailure, 0,
                destinations.getInFlightCount(), destinations.getAppenderFailureCount(),
                destinations.getCloseFailureCount());
    }

    private synchronized Thread startOnce() {
        if (closer == null) {
            destinations.stopAccepting();
            Thread thread = new Thread(null, this::closeDestinations,
                    "enterprise-log-closer-" + IDS.incrementAndGet(), 0, false);
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((ignoredThread, ignoredFailure) -> fatalBackgroundFailure = true);
            closer = thread;
            thread.start();
        }
        return closer;
    }

    private void closeDestinations() {
        try {
            destinations.close();
        } catch (RuntimeException failure) {
            // Composite records ordinary close failures; result reports counts.
        }
    }
}
