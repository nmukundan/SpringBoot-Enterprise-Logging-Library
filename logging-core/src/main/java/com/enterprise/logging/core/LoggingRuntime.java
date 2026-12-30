package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.api.LogLevel;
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

    private final CompositeAppender destinations;
    private final LogDispatcher dispatcher;
    private final LoggerFactory loggerFactory;
    private final LogLevelController levels;

    public LoggingRuntime(LoggingConfiguration configuration, List<? extends Appender> appenders) {
        this(configuration, appenders, Clock.systemUTC());
    }

    // Package-scoped deterministic clock for synchronous tests.
    LoggingRuntime(LoggingConfiguration configuration, List<? extends Appender> appenders, Clock clock) {
        this(configuration, appenders, clock, null);
    }

    public static LoggingRuntime asynchronous(LoggingConfiguration configuration,
                                              List<? extends Appender> appenders) {
        return asynchronous(configuration, appenders, AsyncLoggingConfiguration.defaults());
    }

    public static LoggingRuntime asynchronous(LoggingConfiguration configuration,
                                              List<? extends Appender> appenders,
                                              AsyncLoggingConfiguration asyncConfiguration) {
        return asynchronous(configuration, appenders, Clock.systemUTC(), asyncConfiguration);
    }

    // Preserve the previous package-scoped test factory.
    static LoggingRuntime asynchronous(LoggingConfiguration configuration,
                                       List<? extends Appender> appenders, Clock clock,
                                       int queueCapacity) {
        return asynchronous(configuration, appenders, clock,
                AsyncLoggingConfiguration.dropNew(queueCapacity));
    }

    static LoggingRuntime asynchronous(LoggingConfiguration configuration,
                                       List<? extends Appender> appenders, Clock clock,
                                       AsyncLoggingConfiguration asyncConfiguration) {
        return new LoggingRuntime(configuration, appenders, clock,
                Objects.requireNonNull(asyncConfiguration, "asyncConfiguration"));
    }

    private LoggingRuntime(LoggingConfiguration configuration, List<? extends Appender> appenders,
                           Clock clock, AsyncLoggingConfiguration asyncConfiguration) {
        Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(clock, "clock");
        levels = new LogLevelController(configuration.threshold());
        destinations = new CompositeAppender(appenders);
        if (asyncConfiguration != null) {
            dispatcher = new LogDispatcher(destinations, asyncConfiguration);
            loggerFactory = new LoggerFactory(name -> new AsyncLogger(
                    configuration.serviceName(), name, levels, dispatcher, clock, configuration.security()),
                    dispatcher::isClosed);
        } else {
            dispatcher = null;
            loggerFactory = new LoggerFactory(name -> new SynchronousLogger(
                    configuration.serviceName(), name, levels, destinations, clock, configuration.security()),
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

    /** Current runtime-wide default threshold; named overrides take precedence. */
    public LogLevel getThreshold() {
        return levels.threshold();
    }

    public LogLevel getEffectiveThreshold(String name) {
        return levels.effectiveThreshold(LogEventCapture.requireName(name, "name"));
    }

    /** Trusted application/control-plane code only. No network endpoint is exposed. */
    public void setThreshold(LogLevel threshold) {
        requireOpenForConfiguration();
        levels.setThreshold(threshold);
    }

    /** Set an exact-name override for an existing or future logger in this runtime. */
    public void setLoggerThreshold(String name, LogLevel threshold) {
        requireOpenForConfiguration();
        levels.setLoggerThreshold(name, threshold);
    }

    public void clearLoggerThreshold(String name) {
        requireOpenForConfiguration();
        levels.clearLoggerThreshold(name);
    }

    private void requireOpenForConfiguration() {
        if (isClosed()) {
            throw new IllegalStateException("Logging runtime is closed");
        }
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

    /** Async metric snapshot; synchronous mode reports zero for all fields. */
    public AsyncQueueMetrics getAsyncQueueMetrics() {
        return dispatcher == null ? AsyncQueueMetrics.notApplicable() : dispatcher.metrics();
    }

    public long getRejectedAfterCloseCount() {
        return dispatcher == null ? destinations.getRejectedAfterCloseCount()
                : getAsyncQueueMetrics().rejectedAfterCloseCount();
    }

    /** Async queue admissions; zero for a synchronous runtime. */
    public long getEnqueuedCount() {
        return getAsyncQueueMetrics().enqueuedCount();
    }

    /** New events dropped due to a full queue, including timed-out waits. */
    public long getDroppedFullCount() {
        return getAsyncQueueMetrics().droppedFullCount();
    }

    /** Async events with a failed destination-dispatch attempt. */
    public long getDispatchFailureCount() {
        return getAsyncQueueMetrics().dispatchFailureCount();
    }

    /** Pending async events abandoned after an unexpected worker exit. */
    public long getAbandonedCount() {
        return getAsyncQueueMetrics().abandonedCount();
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
