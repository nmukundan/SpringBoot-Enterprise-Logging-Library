package com.enterprise.logging.core.formatter;

import com.enterprise.logging.api.LogEvent;
import com.enterprise.logging.api.LogFormatter;

import java.util.Objects;

/**
 * Human-readable single-line format. Quoted values escape embedded controls
 * and newlines so one event does not masquerade as several log entries.
 */
public final class PlainTextFormatter implements LogFormatter {

    @Override
    public String format(LogEvent event) {
        Objects.requireNonNull(event, "event");

        StringBuilder out = new StringBuilder(192);
        out.append(event.timestamp()).append(" [").append(event.level()).append(']');
        out.append(" service=");
        FormatSupport.appendString(out, event.serviceName());
        out.append(" logger=");
        FormatSupport.appendString(out, event.loggerName());
        out.append(" thread=");
        FormatSupport.appendString(out, event.threadName());
        out.append(" message=");
        FormatSupport.appendString(out, event.message());
        out.append(" context=");
        FormatSupport.appendContext(out, event.context());
        if (event.exception() != null) {
            out.append(" exception=");
            FormatSupport.appendException(out, event.exception());
        }
        return out.toString();
    }
}
