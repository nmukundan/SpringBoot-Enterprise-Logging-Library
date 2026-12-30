package com.enterprise.logging.core.formatter;

import com.enterprise.logging.api.ExceptionDetails;

import java.util.Map;
import java.util.TreeMap;

/**
 * Shared single-line string escaping and structured metadata rendering.
 * This is deliberately a small encoder for the fixed LogEvent schema, not
 * a general-purpose JSON serialization framework.
 */
final class FormatSupport {
    private FormatSupport() {}

    static void appendString(StringBuilder out, String value) {
        if (value == null) {
            out.append("null");
            return;
        }

        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (Character.isHighSurrogate(ch)) {
                        if (i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                            out.append(ch).append(value.charAt(++i));
                        } else {
                            appendUnicodeEscape(out, '\uFFFD');
                        }
                    } else if (Character.isLowSurrogate(ch)) {
                        appendUnicodeEscape(out, '\uFFFD');
                    } else if (Character.isISOControl(ch) || ch == '\u2028' || ch == '\u2029') {
                        appendUnicodeEscape(out, ch);
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        out.append('"');
    }

    static void appendField(StringBuilder out, String name, String value) {
        appendString(out, name);
        out.append(':');
        appendString(out, value);
    }

    static void appendContext(StringBuilder out, Map<String, String> context) {
        out.append('{');
        boolean first = true;
        // Stable key ordering makes tests and logs easier to compare.
        for (Map.Entry<String, String> entry : new TreeMap<>(context).entrySet()) {
            if (!first) {
                out.append(',');
            }
            appendField(out, entry.getKey(), entry.getValue());
            first = false;
        }
        out.append('}');
    }

    static void appendException(StringBuilder out, ExceptionDetails exception) {
        if (exception == null) {
            out.append("null");
            return;
        }
        out.append('{');
        appendField(out, "type", exception.type());
        out.append(',');
        appendField(out, "message", exception.message());
        // Preserve the previous type/message-only representation when no
        // extended details exist. All added fields use the same escaping.
        if (!exception.stackTrace().isEmpty()) {
            out.append(",\"stackTrace\":[");
            boolean first = true;
            for (String frame : exception.stackTrace()) {
                if (!first) out.append(',');
                appendString(out, frame);
                first = false;
            }
            out.append(']');
        }
        if (exception.cause() != null) {
            out.append(",\"cause\":");
            appendException(out, exception.cause());
        }
        if (!exception.suppressed().isEmpty()) {
            out.append(",\"suppressed\":[");
            boolean first = true;
            for (ExceptionDetails item : exception.suppressed()) {
                if (!first) out.append(',');
                appendException(out, item);
                first = false;
            }
            out.append(']');
        }
        if (exception.truncated()) {
            out.append(",\"truncated\":true");
        }
        out.append('}');
    }

    private static void appendUnicodeEscape(StringBuilder out, char ch) {
        out.append("\\u");
        for (int shift = 12; shift >= 0; shift -= 4) {
            out.append(Character.forDigit((ch >>> shift) & 0xF, 16));
        }
    }
}
