package com.enterprise.logging.api;

/**
 * Framework-independent logging facade exposed to consuming applications.
 *
 * Implementations must support concurrent calls, suppress events below the
 * configured level and isolate ordinary logging-sink failures from callers.
 * Callers must not include secrets or unnecessary personal information.
 */
public interface Logger {

    String getName();

    /**
     * Lets a caller avoid computing expensive messages when a level is disabled.
     */
    boolean isEnabled(LogLevel level);

    /**
     * Central logging operation. Implementations perform level filtering.
     * The throwable may be null when there is no associated exception.
     */
    void log(LogLevel level, String message, Throwable throwable);

    default void log(LogLevel level, String message) {
        log(level, message, null);
    }

    default void trace(String message) {
        log(LogLevel.TRACE, message);
    }

    default void debug(String message) {
        log(LogLevel.DEBUG, message);
    }

    default void info(String message) {
        log(LogLevel.INFO, message);
    }

    default void warn(String message) {
        log(LogLevel.WARN, message);
    }

    default void warn(String message, Throwable throwable) {
        log(LogLevel.WARN, message, throwable);
    }

    default void error(String message) {
        log(LogLevel.ERROR, message);
    }

    default void error(String message, Throwable throwable) {
        log(LogLevel.ERROR, message, throwable);
    }
}
