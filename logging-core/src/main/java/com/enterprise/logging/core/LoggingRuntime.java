package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.CompositeAppender;

import java.time.Clock;
import java.util.List;
import java.util.Objects;

/**
 * One managed logging runtime per application/service instance.
 * Owns shared destinations and a factory for synchronous or async loggers.
 *
 * The existing constructors remain synchronous. Use asynchronous(...) to
 * opt into a shared background dispatcher. Always close at application shutdown.
 */
public final class LoggingRuntime implements AutoCloseable {

    private static final int DEFAULT_ASYNC_QUEUE_CAPACITY = 10_000;

    private final CompositeAppender destinations;
    private final LogDispatcher dispatcher;
    private final LoggerFactory loggerFactory;

    public LoggingRuntime(LoggingConfiguration configuration, List<? extends Appender> appenders) {
        this(configuration, appenders, Clock.systemUTC());
    }

    // Package-scoped deterministic clock for synchronous tests.
    LoggingRuntime(LoggingConfiguration configuration, List<? extends Appender> appenders, Clock clock) {
        this(configuration, appenders, clock, false, 0);
    }

    public static LoggingRuntime asynchronous(LoggingConfiguration configuration,
                                              List<? extends Appender> appenders) {
        return asynchronous(configuration, appenders, Clock.systemUTC(), DEFAULT_ASYNC_QUEUE_CAPACITY);
    }

    // Package-scoped queue capacity and deterministic clock for tests.
    // User-configurable capacity and overflow strategies follow in Step 1.7.
    static LoggingRuntime asynchronous(LoggingConfiguration configuration,
                                       List<? extends Appender> appenders, Clock clock,
                                       int queueCapacity) {
        return new LoggingRuntime(configuration, appenders, clock, true, queueCapacity);
    }

    private LoggingRuntime(LoggingConfiguration configuration, List<? extends Appender> appenders,
                           Clock clock, boolean async, int queueCapacity) {
        Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(clock, "clock");
        if (async && queueCapacity <= 0) {
            throw new IllegalArgumentException("Queue capacity must be positive");
        }
        destinations = new CompositeAppender(appenders);
        if (async) {
            dispatcher = new LogDispatcher(destinations, queueCapacity);
            loggerFactory = new LoggerFactory(name -> new AsyncLogger(
                    configuration.serviceName(), name, configuration.threshold(), dispatcher, clock),
                    dispatcher::isClosed);
        } else {
            dispatcher = null;
            loggerFactory = new LoggerFactory(name -> new SynchronousLogger(
                    configuration.serviceName(), name, configuration.threshold(), destinations, clock),
                    destinations::isClosed);
        }
    }

    public LoggerFactory getLoggerFactory() {
        return loggerFactory;
    }

    public Logger getLogger(String name) {
        return loggerFactory.getLogger(name);
    }

    public Logger getLogger(Class<?> type) {
        return loggerFactory.getLogger(type);
    }

    public boolean isAsynchronous() {
        return dispatcher != null;
    }

    /** True once the runtime no longer accepts new dispatches. */
    public boolean isClosed() {
        return dispatcher == null ? destinations.isClosed() : dispatcher.isClosed();
    }

    /** Count of failed destination-write attempts, including partial fan-out failures. */
    public long getAppenderFailureCount() {
        return destinations.getAppenderFailureCount();
    }

    public long getCloseFailureCount() {
        return destinations.getCloseFailureCount();
    }

    public long getRejectedAfterCloseCount() {
        return dispatcher == null ? destinations.getRejectedAfterCloseCount()
                : dispatcher.getRejectedAfterCloseCount();
    }

    /** Async queue admissions; zero for a synchronous runtime. */
    public long getEnqueuedCount() {
        return dispatcher == null ? 0 : dispatcher.getEnqueuedCount();
    }

    /** Async events dropped by the baseline full-queue policy. */
    public long getDroppedFullCount() {
        return dispatcher == null ? 0 : dispatcher.getDroppedFullCount();
    }

    /** Async events with a failed destination-dispatch attempt. */
    public long getDispatchFailureCount() {
        return dispatcher == null ? 0 : dispatcher.getDispatchFailureCount();
    }

    /** Pending async events abandoned after an unexpected worker exit. */
    public long getAbandonedCount() {
        return dispatcher == null ? 0 : dispatcher.getAbandonedCount();
    }

    @Override
    public void close() {
        if (dispatcher == null) {
            destinations.close();
        } else {
            dispatcher.close();
        }
    }
}
