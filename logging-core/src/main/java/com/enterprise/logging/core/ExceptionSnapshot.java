package com.enterprise.logging.core;

import com.enterprise.logging.api.ExceptionDetails;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/** Captures a bounded immutable exception tree on the producer thread. */
final class ExceptionSnapshot {
    private final LogSecurityConfiguration policy;
    private final IdentityHashMap<Throwable, Boolean> visited = new IdentityHashMap<>();
    private int remaining;

    private ExceptionSnapshot(LogSecurityConfiguration policy) {
        this.policy = policy;
        remaining = policy.maxExceptionNodes();
    }

    static ExceptionDetails capture(Throwable failure, LogSecurityConfiguration policy) {
        return failure == null ? null : new ExceptionSnapshot(policy).visit(failure);
    }

    private ExceptionDetails visit(Throwable failure) {
        if (remaining == 0 || visited.put(failure, Boolean.TRUE) != null) {
            return null;
        }
        remaining--;
        String type = SensitiveDataMasker.sanitize(failure.getClass().getName(),
                LogSecurityConfiguration.MAX_METADATA_CHARS);
        try {
            String message = SensitiveDataMasker.sanitize(failure.getMessage(), policy.maxExceptionMessageChars());
            StackTraceElement[] stack = failure.getStackTrace();
            List<String> frames = new ArrayList<>();
            for (int i = 0; i < Math.min(stack.length, policy.maxStackFrames()); i++) {
                frames.add(SensitiveDataMasker.sanitize(stack[i].toString(),
                        LogSecurityConfiguration.MAX_METADATA_CHARS));
            }
            boolean truncated = stack.length > frames.size();

            // Prioritize the causal chain, then use remaining nodes for suppressed exceptions.
            Throwable originalCause = failure.getCause();
            ExceptionDetails cause = originalCause == null ? null : visit(originalCause);
            truncated |= originalCause != null && cause == null;

            Throwable[] originalSuppressed = failure.getSuppressed();
            List<ExceptionDetails> suppressed = new ArrayList<>();
            int examined = 0;
            for (Throwable item : originalSuppressed) {
                if (remaining == 0 || examined++ >= policy.maxExceptionNodes()) {
                    truncated = true;
                    break;
                }
                ExceptionDetails detail = visit(item);
                if (detail == null) {
                    truncated = true;
                } else {
                    suppressed.add(detail);
                }
            }
            return new ExceptionDetails(type, message, frames, cause, suppressed, truncated);
        } catch (RuntimeException unavailable) {
            // A custom Throwable accessor can fail; never print its raw error.
            return new ExceptionDetails(type, null, List.of(), null, List.of(), true);
        }
    }
}
