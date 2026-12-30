# 11 — Step 1.8: Security, bounded event size and structured exceptions

## Purpose

Diagnostic logs must not become a copy of sensitive customer records or credentials. A 10,000-entry queue bounds the number of events, not their memory footprint. This step adds a default-on security policy shared by the synchronous and asynchronous paths. No third-party logging framework has been added.

## Classes and data flow

```mermaid
flowchart TD
    A[Application Logger call] --> B{Level enabled?}
    B -->|No| X[Return]
    B -->|Yes| C[LogEventCapture on caller]
    C --> D[SensitiveDataMasker]
    C --> E[ExceptionSnapshot]
    P[LogSecurityConfiguration] --> D
    P --> E
    D --> I[Immutable LogEvent]
    E --> I
    I -->|Sync| F[Composite appender]
    I -->|Async| Q[Bounded queue]
    Q --> W[Dispatcher]
    W --> F
    F --> J[JSON or plain text]
```

| Class | Responsibility |
|---|---|
| LogSecurityConfiguration | Immutable MDC allowlist, per-field limits, stack-frame and global exception-node limits |
| SensitiveDataMasker | Case-insensitive known-pattern redaction; bounded input and output; selects allowed MDC keys |
| ExceptionSnapshot | Copies sanitized exception diagnostics, prioritizes causes before suppressed exceptions, detects cycles |
| ExceptionDetails | Immutable tree of type, message, stack frame strings, optional cause, suppressed list and truncation flag |
| LogEventCapture | Builds safe event on caller thread before queue admission or direct delivery |
| FormatSupport | Encodes extended exception structure in both formats with the original single-line escaping |

Neither CustomMDC nor the original Throwable is mutated. An async event never retains the original Throwable. The dispatcher does not re-read MDC or perform masking after admission.

## Default policy

| Field | Default | Hard ceiling |
|---|---:|---:|
| Allowed MDC keys | requestId, correlationId, traceId, spanId | 16 keys, 64 characters each |
| Message | 4096 | 8192 |
| MDC value | 256 | 512 |
| Exception message per node | 1024 | 2048 |
| Metadata including each stack-frame string | 256 | 256 |
| Stack frames per exception | 16 | 32 |
| Exception nodes across causes and suppressed exceptions | 4 | 8 |

Text limits are UTF-16 code units, not encoded bytes. Oversized strings are replaced completely with [OVERSIZE] (or asterisks if the configured limit is shorter); the policy never emits an unmasked prefix. Replacement can expand text, so the output is checked again. Known secret examples: labeled passwords, tokens, API keys, secrets, card numbers, SSNs, private keys, cookie/authorization header lines, Bearer/Basic credentials and hyphenated SSNs. Quoted values with escapes are handled. Headers intentionally mask the rest of their line, which can hide other diagnostic text. Redaction occurs across message, retained MDC values, metadata, exception messages and frame strings. Unknown MDC keys are omitted, not rendered with a value. Allowlisting an obviously sensitive key is rejected.

The built-in policy is conservative and cannot detect all forms of sensitive information, arbitrary unlabeled values, multiline secrets or arbitrary encodings. Do not pass raw request bodies, headers, PII, credentials or unstructured external input to loggers. Choose safe identifiers and safe exception messages. Direct custom producers constructing LogEvent or calling appenders bypass the built-in capture boundary and own sanitization.

## Usage

Existing two-argument LoggingConfiguration constructors use secure defaults; existing SynchronousLogger constructors also retain compatibility. A service can explicitly configure allowed keys and limits:

```java
LogSecurityConfiguration security = new LogSecurityConfiguration(
    Set.of("requestId", "correlationId", "tenantId"),
    2048, 128, 512, 12, 3);

LoggingConfiguration config = new LoggingConfiguration(
    "policy-service", LogLevel.INFO, security);

try (LoggingRuntime runtime = LoggingRuntime.asynchronous(
        config, List.of(new ConsoleAppender(new JsonFormatter())))) {
    Logger logger = runtime.getLogger("PolicyService");
    try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
            "requestId", "REQ-1",
            "password", "demo-only"))) {
        logger.info("Policy created token=synthetic-secret");
    }
}
```

Output contains requestId and token=[REDACTED], but not the password MDC entry. Redaction does not remove the original context from the application thread; the scope still restores the previous map on exit.

## Exception behavior

ExceptionDetails keeps type and nullable message, and adds stackTrace, cause, suppressed and truncated. The two-argument constructor remains valid; extended fields are emitted only when present (truncated only when true). Omitted frames, node limits, repeated/cyclic nodes and failing custom Throwable accessors set the local truncation flag. With a sufficiently large budget ordinary exceptions include their causal and suppressed trees; not every stack frame is necessarily retained. Oversized strings show their replacement marker. A caller can safely read these immutable snapshots even if another thread later changes the Throwable.

Both formatters escape embedded newlines, quotes and control characters so exception output remains one physical log line rather than multiple forged records. The JSON schema is additive for extended exception details; update strict downstream schema validators to accept those fields.

## Memory and performance trade-offs

A bounded queue now holds bounded retained event payloads from built-in loggers. The ceiling is not a precise JVM heap or serialized-byte budget: string representation, map/tree object overhead, encoding expansion, other in-flight events and appenders add cost. At defaults, exception frame strings alone can retain up to 4 × 16 × 256 code units per event. Tune capacity and field limits together; 10,000 maximum-sized events can still consume significant memory. Caller-owned strings/context and Throwable arrays remain outside the queue budget. Java's getStackTrace/getSuppressed methods may create temporary arrays before the retained size is reduced. Masking uses bounded-input regular expressions; it adds producer CPU cost and is not a measured latency guarantee. Phase 1.11 will benchmark the pipeline.

## Run and test

From repository root:

```bash
./gradlew clean build
./gradlew :logging-core:securityDemo
```

The synthetic demo shows correlation ID and request ID retained, sensitive MDC omitted, message and exception values masked, causes/suppressed frames structured, and oversized text replaced. Existing demo, asyncDemo and overflowDemo are still available.

Tests cover known patterns and quoted values, allowlist/default/custom behavior, immutable scope and exception capture, metadata/field bounds, node limits and cyclic causes, failing exception accessors, async parity and both formatters.

## Interview questions

**Why mask before enqueueing instead of when formatting?** Unmasked data would otherwise sit in memory in the queue and be passed to any appender. Applying policy at the common producer capture boundary protects both delivery modes.

**Why use an allowlist instead of a denylist for MDC?** New context keys do not leak by default. The denylist of obvious secret key names supplements, but does not replace, the explicit allowlist.

**How does this protect against out-of-memory errors?** It reduces worst-case retained payload size in addition to limiting queue capacity. It cannot bound unrelated application memory or temporary copies; benchmark and budget the queue.

**Why not just call Throwable.printStackTrace()?** That can generate enormous unstructured multiline output and expose secrets. Snapshot only bounded, sanitized diagnostics; maintain a single-line structured record.

**Does masking guarantee no secrets ever appear?** No. It is defense-in-depth. Do not log sensitive values in the first place.

## Next step

Phase 1.9 — file rotation by size/time with retention, and controlled dynamic log-level configuration.
