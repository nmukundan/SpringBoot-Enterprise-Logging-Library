package com.enterprise.logging.core;

import com.enterprise.logging.api.LogLevel;
import com.enterprise.logging.api.Logger;

/**
 * Tiny runnable demonstration of level filtering before real appenders are introduced.
 * Uses synthetic messages and no external dependencies.
 */
public final class LoggingDemo {

    private LoggingDemo() {}

    public static void main(String[] args) {
        Logger logger = new SynchronousLogger("policy-service", "PolicyService", LogLevel.INFO,
                event -> System.out.printf("%s [%s] %s: %s%n",
                        event.timestamp(), event.level(), event.loggerName(), event.message()));

        logger.debug("This message is filtered out");
        logger.info("Creating policy");
        logger.warn("Policy validation took longer than expected");
        logger.error("Policy creation failed");
    }
}
