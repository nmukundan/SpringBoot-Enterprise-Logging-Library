# 05 — Step 1.2: Immutable LogEvent and synchronous logger

## What changed?

- `logging-api` now exposes the immutable `LogEvent` and `ExceptionDetails` records.
- `logging-core` contains `SynchronousLogger`, the first real `Logger` implementation.
- Gradle demo demonstrates INFO threshold filtering. A plain JDK `Consumer<LogEvent>` is the temporary output boundary. Dedicated Appender and Formatter interfaces come in 1.3.
- No external logging frameworks or Spring are used.

## Implementation flow

```mermaid
sequenceDiagram
  participant Business as Application thread
  participant Logger as SynchronousLogger
  participant Event as LogEvent
  participant Sink as Consumer
  Business->>Logger: info(message)
  Logger->>Logger: log(INFO, message, null)
  Logger->>Logger: Is INFO at least threshold?
  alt Below threshold
    Logger-->>Business: return without creating event
  else Enabled
    Logger->>Event: capture time, metadata and context snapshot
    Logger->>Sink: accept(event) on same thread
    alt Consumer throws RuntimeException
      Logger->>Logger: increment atomic failure counter
    end
    Logger-->>Business: return
  end
```

### Class relationships

```mermaid
classDiagram
  class Logger {
    <<interface>>
    +getName() String
    +isEnabled(LogLevel) boolean
    +log(LogLevel, String, Throwable)
    +info(String)
    +error(String, Throwable)
  }
  class LogEvent {
    <<record>>
    Instant timestamp
    LogLevel level
    String serviceName
    String loggerName
    String threadName
    String message
    Map context
    ExceptionDetails exception
  }
  class ExceptionDetails {
    <<record>>
    String type
    String message
  }
  class SynchronousLogger {
    -LogLevel threshold
    -Consumer sink
    -Clock clock
    -AtomicLong sinkFailureCount
    +getSinkFailureCount() long
  }
  Logger <|.. SynchronousLogger
  SynchronousLogger ..> LogEvent : creates
  LogEvent --> ExceptionDetails : optional
  LogEvent --> LogLevel
```

## Walkthrough

1. A consuming service calls `logger.info("Creating policy")`. The default `Logger.info` delegates to `log(INFO, message, null)`.
2. `SynchronousLogger.isEnabled` delegates to `LogLevel.isAtLeast(threshold)`. With INFO configured, TRACE and DEBUG are rejected. INFO, WARN and ERROR are accepted.
3. Only enabled events create a `LogEvent`. The record stores `Instant` (an absolute UTC timeline value), caller thread name, service, logger, severity, message and optional exception metadata. The context map is empty until Step 1.5.
4. A `record` prevents reassignment of components but does not make mutable fields deeply immutable. The compact constructor uses `Map.copyOf` to make a defensive, unmodifiable snapshot. String keys/values, Instant, enums and the nested exception record are immutable.
5. The original mutable Throwable is not retained. We capture its class name and message. Exception stack traces, causes and redaction will be implemented in Step 1.8; avoid real sensitive data now.
6. The injected `Consumer<LogEvent>` receives the event on the application thread. It is a JDK functional interface; passing a lambda demonstrates dependency inversion and prepares for the Appender strategy. It must be thread-safe if multiple producers call the logger.
7. If the sink throws an ordinary RuntimeException, the logger isolates it from business code and increments an AtomicLong failure counter. No retry or delivery guarantee is implied; a sink might have partially written before throwing. JVM errors are not swallowed, and invalid API arguments can still throw.
8. The `Clock` dependency is injectable for deterministic tests. The default uses UTC.

## Run it

Git Bash:

```bash
./gradlew clean build
./gradlew :logging-core:demo
```

Windows PowerShell:

```powershell
.\gradlew.bat clean build
.\gradlew.bat :logging-core:demo
```

Illustrative output (timestamps vary):

```text
2025-01-01T12:00:00Z [INFO] PolicyService: Creating policy
2025-01-01T12:00:00Z [WARN] PolicyService: Policy validation took longer than expected
2025-01-01T12:00:00Z [ERROR] PolicyService: Policy creation failed
```

The DEBUG statement is never delivered. The demo's callback prints simple text only; reusable formatting, console and file appenders follow in Step 1.3.

## What the tests verify

- Existing four API tests from 1.1.
- Three new LogEvent tests: defensive context copying, immutable metadata, invalid required fields.
- Seven new logger tests: severity filter matrix, captured metadata, exception snapshot, disabled-event early return, sink failure and counter, four concurrent producer threads using a thread-safe sink, configuration validation.

Total: 14 JUnit tests defined. Check CI and local reports for the actual result. No timing or throughput guarantee is established by the basic concurrency test.

## Interview Q&A

**Why is LogEvent immutable?** Multiple threads may eventually pass the same event across a queue. An immutable snapshot cannot change after creation and lets the consumer see producer metadata consistently.

**Does a record automatically make everything immutable?** No. A record's references are final, but collection objects may still be mutable. Use defensive immutable copies and immutable component types.

**Why filter before creating a LogEvent?** Disabled logs need no event allocation, exception metadata capture or I/O. An enabled check also lets application code avoid expensive message construction (Java evaluates arguments before invoking a method).

**Is the synchronous logger thread-safe?** Its configuration and event snapshots are immutable; its failure counter is atomic. The injected consumer must itself support concurrent use. The initial concurrency test uses a ConcurrentLinkedQueue. We will build thread-safe appenders and a managed runtime in later milestones.

**Why inject a Clock and a Consumer?** Dependency inversion and testability: tests can use a fixed timestamp and in-memory sink instead of disk/network I/O.

**Why not use a BlockingQueue already?** We are first isolating level filtering and event construction, then adding output strategies, MDC and the producer-consumer layer as distinct steps. Synchronous I/O can block a request; asynchronous dispatch addresses the trade-off later.

**Can this be used for audit records?** No durability is promised. It is diagnostic logging only; regulated audit records need a separate reliable mechanism.

## Next

Step 1.3 — add Appender and LogFormatter interfaces, console and file appenders, and plain-text/JSON formatting. MDC, asynchronous dispatch, bounded queues, secure masking, file rotation, metrics and publishing remain in the agreed roadmap.
