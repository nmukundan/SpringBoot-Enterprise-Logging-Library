package com.enterprise.logging.core;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Defense-in-depth redaction of known secret patterns. Never attempts to
 * identify arbitrary unlabeled secrets. All patterns operate on bounded input.
 */
final class SensitiveDataMasker {
    static final String REDACTED = "[REDACTED]";
    static final String OVERSIZE = "[OVERSIZE]";

    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)\\b(bearer|basic)\\s+[^\\s,;\"']+");
    // Headers can contain spaces, multiple tokens and semicolons. Drop the
    // rest of that field's line instead of guessing which token is sensitive.
    private static final Pattern SENSITIVE_HEADER = Pattern.compile(
            "(?i)(\\b(?:authorization|cookie|set[-_ ]?cookie)[\"']?\\s*[:=]\\s*)[^\\r\\n]*");
    private static final Pattern LABELED_SECRET = Pattern.compile(
            "(?i)(\\b(?:password|passwd|pwd|(?:client[-_ ]?)?secret|api[-_ ]?key"
                    + "|(?:access[-_ ]?|refresh[-_ ]?)?token|authorization|ssn"
                    + "|social[-_ ]?security[-_ ]?number|(?:credit[-_ ]?)?card[-_ ]?number"
                    + "|cvv|cvc|private[-_ ]?key|cookie|set[-_ ]?cookie)[\"']?\\s*[:=]\\s*)"
                    + "(?:\"(?:\\\\.|[^\"\\\\])*+(?:\"|\\z)"
                    + "|'(?:\\\\.|[^'\\\\])*+(?:'|\\z)|[^\\s,;]+)");
    private static final Pattern SSN = Pattern.compile("(?<!\\d)\\d{3}-\\d{2}-\\d{4}(?!\\d)");

    private SensitiveDataMasker() {}

    static boolean isSensitiveKey(String key) {
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return normalized.contains("password") || normalized.contains("passwd")
                || normalized.equals("pwd") || normalized.contains("secret")
                || normalized.contains("apikey") || normalized.contains("token")
                || normalized.contains("authorization") || normalized.contains("ssn")
                || normalized.contains("socialsecurity") || normalized.contains("cardnumber")
                || normalized.contains("cvv") || normalized.contains("cvc")
                || normalized.contains("privatekey") || normalized.contains("cookie");
    }

    static String sanitize(String text, int limit) {
        if (text == null) {
            return null;
        }
        // Never truncate raw input: a prefix of a secret could otherwise escape.
        if (text.length() > limit) {
            return marker(limit);
        }
        String masked = SENSITIVE_HEADER.matcher(text).replaceAll("$1" + REDACTED);
        masked = CREDENTIAL.matcher(masked).replaceAll("$1 " + REDACTED);
        masked = LABELED_SECRET.matcher(masked).replaceAll("$1" + REDACTED);
        masked = SSN.matcher(masked).replaceAll(REDACTED);
        return masked.length() > limit ? marker(limit) : masked;
    }

    private static String marker(int limit) {
        return limit >= OVERSIZE.length() ? OVERSIZE : "*".repeat(limit);
    }

    static Map<String, String> context(Map<String, String> source, LogSecurityConfiguration policy) {
        Map<String, String> safe = new HashMap<>();
        // Iterate only configured keys, not arbitrary caller-supplied data.
        for (String key : policy.allowedMdcKeys()) {
            String value = source.get(key);
            if (value != null) {
                safe.put(key, sanitize(value, policy.maxContextValueChars()));
            }
        }
        return safe;
    }
}
