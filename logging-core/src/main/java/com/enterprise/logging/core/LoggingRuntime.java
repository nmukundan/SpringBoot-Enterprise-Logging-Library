package com.enterprise.logging.core;

import com.enterprise.logging.api.Appender;
import com.enterprise.logging.api.Logger;
import com.enterprise.logging.core.appender.CompositeAppender;

import java.time.Clock;
import java.util.List;
import java.util.Objects;

/**
 * One managed logging runtime per application/service instance.
 * Owns shared destinations and the factory that creates named loggers.
 *
 * Construct at startup, share it (or its factory) with application code,
 * and close it once at orderly shutdown. There is no global static singleton.
 */
public final class LoggingRuntime implements AutoCloseable {

    private final CompositeAppender destinations;
    private final LoggerFactory loggerFactory;

    public LoggingRuntime(LoggingConfiguration configuration, List<? extends Appender> appenders) {
        this(configuration, appenders, Clock.systemUTC());
    }

    // Package-scoped deterministic clock for tests.
    LoggingRuntime(LoggingConfiguration configuration, List<? extends Appender> appenders, Clock clock) {
        Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(clock, "clock");
        destinations = new CompositeAppender(appenders);
        loggerFactory = new LoggerFactory(name -> new SynchronousLogger(
                configuration.serviceName(), name, configuration.threshold(), destinations, clock),
                destinations::isClosed);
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

    public boolean isClosed() {
        return destinations.isClosed();
    }

    /** Count of failed destination-write attempts, including partial fan-out failures. */
    public long getAppenderFailureCount() {
        return destinations.getAppenderFailureCount();
    }

    public long getCloseFailureCount() {
        return destinations.getCloseFailureCount();
    }

    public long getRejectedAfterCloseCount() {
        return destinations.getRejectedAfterCloseCount();
    }

    @Override
    public void close() {
        destinations.close();
    }
}
