# 12 — Step 1.9: File rotation and dynamic log-level configuration

## Why?

A service running for weeks should not append forever to a single file. Rolling files limit active file size and retain a finite number of recent archives. During troubleshooting, operators may also need DEBUG logging for just one class without restarting the service.

## New and updated classes

| Class | Responsibility |
|---|---|
| RollingFileConfiguration | Immutable maximum encoded file bytes, UTC rotation interval and retained archive count |
| RollingFileAppender | Serializes writes, rotates a nonempty active file and applies retention |
| LogLevelController | AtomicReference of immutable default threshold and exact-name override map |
| LoggingRuntime | Owns one controller; exposes trusted management methods |
| SynchronousLogger / AsyncLogger | Read the effective threshold on the producer, before capturing an event |
| FileAppender | Unchanged simple append-only behavior; rotation is opt-in |

```mermaid
flowchart TD
  A[Application thread] --> L[Existing named Logger]
  C[LoggingRuntime configuration API] --> S[Atomic level snapshot]
  S --> L
  L --> E{Effective threshold permits level?}
  E -->|No| R[Return]
  E -->|Yes| B[Sanitize and capture immutable event]
  B -->|Sync| F[CompositeAppender]
  B -->|Async| Q[Bounded queue]
  Q --> W[Dispatcher]
  W --> F
  F --> O[ConsoleAppender]
  F --> P[RollingFileAppender]
  P --> D[Active UTF-8 file]
  P --> H[Retained numbered archives]
```

## 1. Rolling file configuration

```java
RollingFileConfiguration rolling = new RollingFileConfiguration(
    10 * 1024 * 1024L,  // 10 MiB max active file
    Duration.ofDays(1), // UTC day bucket
    5                  // Keep at most 5 archived files
);

try (LoggingRuntime runtime = LoggingRuntime.asynchronous(
        new LoggingConfiguration("policy-service", LogLevel.INFO),
        List.of(new RollingFileAppender(
            Path.of("logs/policy-service.jsonl"), new JsonFormatter(), rolling)))) {
    runtime.getLogger("PolicyService").info("Policy created");
}
```

Defaults: 10 MiB, one UTC day, five archives. The interval must be a positive whole number of seconds (up to 365 days); count must be 1–1000; byte limit must be positive. Size and time triggers are both enabled. The two- and three-argument LoggingConfiguration constructors keep their previous behavior. RollingFileAppender is a new strategy, not a change to the original FileAppender.

### Rotation algorithm

```mermaid
flowchart TD
    A[Format event into UTF-8 bytes plus LF] --> B{Record larger than max file bytes?}
    B -->|Yes| R[Reject appender write; count destination failure]
    B -->|No| C{Nonempty file and next record crosses size or time bucket?}
    C -->|No| W[Write complete record; flush]
    C -->|Yes| D[Close active file]
    D --> E[Move active to next numbered archive]
    E --> F[Delete oldest archives above retention count]
    F --> G[Open new active file]
    G --> W
```

- Byte accounting uses UTF-8 bytes, not Java String.length(); LF is included. Exact fits are allowed.
- Oversized single records are rejected rather than split, truncated or allowed to defeat the limit. The composite counts the failed destination and continues other appenders.
- Time buckets use floor(epoch seconds / interval seconds) from the appender's clock. A one-day interval switches at midnight UTC; a one-hour interval at UTC hour boundaries. Evaluation happens on append, not via a timer, so idle files do not rotate and empty files are not archived.
- For asynchronous logging, rotation follows processing/write time, not the original producer timestamp. A backward clock jump does not trigger a time rollover.
- Synchronizing append and close means no two threads can rename or write via the same appender simultaneously; there is one file owner per service instance. Async usage performs formatting, disk I/O and rotation on its worker.

### File naming and retention

The appender keeps the configured active path, e.g. policy-service.jsonl. Archives have the exact reserved suffix .roll- followed by a positive 19-digit decimal sequence:

```text
policy-service.jsonl.roll-0000000000000000007
policy-service.jsonl.roll-0000000000000000008
policy-service.jsonl
```

With maxArchives=2, the example contains two archives plus the active file. The highest recognized sequence determines the next name (no replacement of an existing archive); the lowest sequence is removed first. Retention runs at startup and after rotation. Other filenames and non-regular archive entries are ignored. Use a dedicated directory and reserve that namespace exclusively for this appender. Never point two processes, another file appender or an external rotation tool at the same active file.

On restart, an existing active file's byte count is read from disk; its last-modified time approximates its previous time bucket. This is not a persisted creation timestamp. The next append can rotate an existing full or stale file. This approach avoids a sidecar state file. Normal running assumes no external modification of the file.

When all files were produced under the same policy and cleanup succeeds, at most (maxArchives + 1) × maxFileBytes of file content is retained, excluding filesystem overhead. An existing oversized file, altered limits, external writes, I/O failures or failed deletion may exceed that estimate. Retention is by count, not archive age or total-size sweeps; no compression or fsync durability guarantee is provided. Rotation is not a transactional crash-recovery protocol. On ordinary I/O errors the appender invalidates its stream, reports a failure and reopens/recounts bytes on the next write; it does not retry the failed event. Partial records after a failed write or crash are possible. More failure/lifecycle work follows in Step 1.10.

## 2. Dynamic log levels

The immutable LoggingConfiguration is startup input, not live mutable state. Each LoggingRuntime creates its own LogLevelController and shares it among named loggers. The independent SynchronousLogger constructor remains fixed.

```java
Logger policy = runtime.getLogger("PolicyService");
Logger validator = runtime.getLogger("PolicyValidator");

runtime.setThreshold(LogLevel.DEBUG);
policy.debug("Enabled on the same existing logger");

runtime.setLoggerThreshold("PolicyValidator", LogLevel.WARN);
validator.info("Filtered by exact-name override");

runtime.clearLoggerThreshold("PolicyValidator");
validator.debug("Uses runtime default again");
```

| Method | Meaning |
|---|---|
| getThreshold() | Current runtime-wide default |
| setThreshold(level) | Change runtime-wide default |
| getEffectiveThreshold(name) | Exact-name override if set, otherwise current default |
| setLoggerThreshold(name, level) | Change the named logger's threshold (existing or future) |
| clearLoggerThreshold(name) | Remove override, restoring default behavior |

A name is exact (Policy does not implicitly affect Policy.Child). A runtime supports at most 1024 named overrides. LogLevelController stores a State record in an AtomicReference: administrative changes copy the override map and atomically publish a replacement state. Reads use one immutable snapshot, with no blocking lock on the producer path. Concurrent updates to different names do not overwrite each other. Runtime instances are independent; existing logger identity and destination ownership are unchanged. Filter decisions use the effective level at the start of each call, not the level at dispatch time. A change can race an already-started call, and accepted queued events are never re-filtered or removed.

Only trusted application code should call these configuration methods; an already-closed runtime rejects updates. A concurrent close may race a configuration update but cannot reopen the runtime or admit new events. There is no HTTP admin API, file watcher, cross-process config synchronization or persistence yet. Restart resets levels to startup configuration. In Phase 2, administration requires appropriate authentication, authorization, change auditing, and controls on DEBUG/TRACE exposure.

## 3. Run and validate

```bash
./gradlew clean build
./gradlew :logging-core:rollingDemo
```

The demo creates a new directory under logging-core/build/demo-logs/rotation-* for each run. With a one-KiB byte limit and two retained archives, inspect the printed file names and sizes. The console includes DEBUG after the runtime update, excludes the initial DEBUG and the validator's overridden INFO, and shows the validator's DEBUG after clearing the override.

Tests cover exact UTF-8 byte boundaries, deterministic UTC time rollover with a test Clock, idle/backward clock handling, oldest-first retention, unrelated-file preservation, restart recovery, oversized-write isolation, concurrent writes and close validation. Level tests cover existing/future loggers, override precedence, runtime isolation, async queue semantics, concurrent configuration updates and invalid/closed-runtime management calls.

## Interview Q&A

**Why create a separate RollingFileAppender?** Appender is the Strategy interface. This adds a new strategy without breaking existing FileAppender consumers.

**Why use UTF-8 bytes rather than characters?** Disk limits are in bytes; Unicode code points may encode to multiple bytes.

**Why use AtomicReference for level configuration?** Many log calls read the configuration while controlled updates are infrequent. One immutable snapshot avoids inconsistent reads and lost independent updates without locking every log call.

**What happens to DEBUG events already enqueued when the threshold becomes ERROR?** They are still dispatched. Level filtering is a producer-side decision; the dispatcher delivers accepted events unless a separate failure/loss condition occurs.

**Can multiple pods write to the same rolling file?** No. This appender intentionally coordinates only threads within one instance. Use one owner per file, distinct paths, or JSON stdout and a centralized collector.

**What is the difference between file retention and durable audit?** Retention deletes older diagnostic records by design. Audit requirements need a separate durable, access-controlled pipeline.

## Next

Step 1.10 — failure isolation and graceful bounded shutdown.
