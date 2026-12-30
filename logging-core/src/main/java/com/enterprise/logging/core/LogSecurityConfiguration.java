package com.enterprise.logging.core;

import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Immutable producer-side security/size policy. Limits are UTF-16 code units
 * (not serialized bytes). Hard ceilings keep configuration bounded as well.
 */
public record LogSecurityConfiguration(Set<String> allowedMdcKeys,
                                       int maxMessageChars, int maxContextValueChars,
                                       int maxExceptionMessageChars,
                                       int maxStackFrames, int maxExceptionNodes) {
    private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,63}");
    static final int MAX_METADATA_CHARS = 256;

    public LogSecurityConfiguration {
        allowedMdcKeys = Set.copyOf(Objects.requireNonNull(allowedMdcKeys, "allowedMdcKeys"));
        if (allowedMdcKeys.size() > 16) {
            throw new IllegalArgumentException("At most 16 MDC keys may be allowlisted");
        }
        for (String key : allowedMdcKeys) {
            if (!KEY.matcher(key).matches() || SensitiveDataMasker.isSensitiveKey(key)) {
                throw new IllegalArgumentException("Invalid or sensitive MDC allowlist key");
            }
        }
        validate(maxMessageChars, 8192, "maxMessageChars");
        validate(maxContextValueChars, 512, "maxContextValueChars");
        validate(maxExceptionMessageChars, 2048, "maxExceptionMessageChars");
        validate(maxStackFrames, 32, "maxStackFrames");
        validate(maxExceptionNodes, 8, "maxExceptionNodes");
    }

    public static LogSecurityConfiguration defaults() {
        return new LogSecurityConfiguration(Set.of("requestId", "correlationId", "traceId", "spanId"),
                4096, 256, 1024, 16, 4);
    }

    private static void validate(int value, int max, String field) {
        if (value < 1 || value > max) {
            throw new IllegalArgumentException(field + " must be between 1 and " + max);
        }
    }
}
