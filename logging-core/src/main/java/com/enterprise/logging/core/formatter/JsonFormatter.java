package com.enterprise.logging.core.formatter;

import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogFormatter;

import java.util.Objects;

/**
 * Stateless, dependency-free JSON formatter for the fixed LogEvent schema.
 */
public final class JsonFormatter implements LogFormatter {

    @Override
    public String format(LogEvent event) {
        Objects.requireNonNull(event, "event");

        StringBuilder out = new StringBuilder(256);
        out.append('{');
        FormatSupport.appendField(out, "timestamp", event.timestamp().toString());
        out.append(',');
        FormatSupport.appendField(out, "level", event.level().name());
        out.append(',');
        FormatSupport.appendField(out, "service", event.serviceName());
        out.append(',');
        FormatSupport.appendField(out, "logger", event.loggerName());
        out.append(',');
        FormatSupport.appendField(out, "thread", event.threadName());
        out.append(',');
        FormatSupport.appendField(out, "message", event.message());
        out.append(",\"context\":");
        FormatSupport.appendContext(out, event.context());
        out.append(",\"exception\":");
        FormatSupport.appendException(out, event.exception());
        return out.append('}').toString();
    }
}
