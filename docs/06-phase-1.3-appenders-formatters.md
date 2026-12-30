# 06 — Step 1.3: Appenders and formatters

## What have we built?

| Type | Module | Responsibility |
|---|---|---|
| Appender | logging-api | Destination strategy: accept and deliver a LogEvent; optionally close resources |
| LogFormatter | logging-api | Format strategy: render a LogEvent as one line with no terminator |
| ConsoleAppender | logging-core | Write a formatted line to a caller-owned PrintStream (System.out by default) |
| FileAppender | logging-core | Append UTF-8 records to a file with a BufferedWriter |
| PlainTextFormatter | logging-core | Human-readable output |
| JsonFormatter | logging-core | Fixed-schema, newline-ready structured JSON |
| FormatSupport | logging-core (internal) | Shared string escaping, deterministic context rendering, exception metadata |

All production code uses Java standard-library classes. No SLF4J, Log4j, Logback, Jackson or Spring dependency is introduced. Our JSON encoder is intentionally restricted to the LogEvent schema, not an arbitrary object serializer.

## Design

```mermaid
flowchart TD
    A[Business thread] --> L[SynchronousLogger]
    L --> F{Level enabled?}
    F -->|No| R[Return]
    F -->|Yes| E[Immutable LogEvent]
    E --> AP[Appender]
    AP --> LF[LogFormatter]
    LF -->|Formatted line| AP
    AP --> C[Console or file I/O]
```

```mermaid
classDiagram
    class Consumer {
        <<interface>>
        +accept(event)
    }
    class Appender {
        <<interface>>
        +append(event)
        +accept(event)
        +close()
    }
    class LogFormatter {
        <<interface>>
        +format(event) String
    }
    class ConsoleAppender {
        -PrintStream output
        -LogFormatter formatter
        +append(event)
    }
    class FileAppender {
        -BufferedWriter writer
        -LogFormatter formatter
        -boolean closed
        +append(event)
        +close()
    }
    Consumer <|-- Appender
    Appender <|.. ConsoleAppender
    Appender <|.. FileAppender
    LogFormatter <|.. JsonFormatter
    LogFormatter <|.. PlainTextFormatter
    ConsoleAppender --> LogFormatter
    FileAppender --> LogFormatter
    SynchronousLogger --> Consumer
```

### Sequence of an enabled synchronous file log

```mermaid
sequenceDiagram
    participant App as Application thread
    participant Log as SynchronousLogger
    participant FA as FileAppender
    participant Format as JsonFormatter
    participant Writer as BufferedWriter
    App->>Log: info(message)
    Log->>Log: check threshold and create LogEvent
    Log->>FA: accept(event)
    FA->>FA: append(event), acquire monitor
    FA->>Format: format(event)
    Format-->>FA: one-line JSON
    FA->>Writer: write(line and LF)
    FA->>Writer: flush()
    Writer-->>FA: return
    FA-->>Log: release monitor and return
    Log-->>App: return
```

The application thread still performs I/O. We deliberately do not add async workers yet.

## Why two interfaces?

Destination and representation are independent axes of change. A console can use JSON or plain text, and so can a file. The Strategy pattern lets us combine them without changing the Logger or duplicating four implementations.

```java
Appender console = new ConsoleAppender(new PlainTextFormatter());
Logger logger = new SynchronousLogger("policy-service", "PolicyService", LogLevel.INFO, console);
logger.info("Creating policy");

try (Appender file = new FileAppender(Path.of("logs", "policy.jsonl"), new JsonFormatter())) {
    Logger fileLogger = new SynchronousLogger("policy-service", "PolicyService", LogLevel.INFO, file);
    fileLogger.info("Creating policy");
}
```

Both appenders implement the same API. Because Appender extends the JDK Consumer interface, its default accept(event) delegates to append(event). This is compatible with the already-implemented SynchronousLogger constructor. Existing lambda consumers still work. We have not changed the public Logger contract. Centralized configuration, fan-out and managed appender ownership arrive in Step 1.4.

## How the appenders work

**Console:** The formatter is invoked first. PrintStream.println writes the line, using the stream's encoding and platform line separator. A monitor on the shared PrintStream coordinates built-in appender writes and error checks. PrintStream often suppresses I/O exceptions, so checkError detects a failed output and the appender turns it into an UncheckedIOException. The logger isolates/counts that failure. The stream belongs to its caller; close does not close System.out or an injected stream.

**File:** Creates parent directories when necessary, opens a BufferedWriter using UTF-8 and CREATE/WRITE/APPEND, then writes each formatted event followed by a single LF and flushes. Reopening appends rather than truncating. The caller supplies a trusted configured path, not user-controlled input. The file appender owns the writer; use try-with-resources to close it. File open errors are checked IOExceptions; subsequent I/O errors are UncheckedIOExceptions. Repeated close is safe and append after close is rejected.

### Concurrency

The two built-in formatters are stateless. Each invocation uses a fresh local StringBuilder. Sharing a formatter is safe.

FileAppender.append and close are synchronized instance methods. Only one thread can write a record or close the shared writer at a time. This prevents interleaving of records among concurrent producers sharing the same appender instance. It does not coordinate two independent appenders or JVMs writing the same path. Use one owner per file; managed sharing follows in Step 1.4. Console writes are synchronized on the stream itself.

Flushing each event improves log visibility but increases I/O latency. It does **not** mean fsync or guaranteed durability after a crash. Batching and async dispatch are later steps. File rotation, bounded retention and shutdown management are not implemented yet.

### JSON formatting

Example (one JSON object per line, actual timestamps and thread names vary):

```json
{"timestamp":"2025-01-01T12:00:00Z","level":"INFO","service":"policy-service","logger":"PolicyService","thread":"main","message":"Creating policy","context":{},"exception":null}
```

The output has stable field names, a nested context map, and nullable exception metadata. Context keys are sorted for deterministic output. String values escape double quotes, backslashes, controls, and line separators. Valid Unicode is preserved; malformed unpaired UTF-16 surrogates become replacement characters. A null exception message is rendered as JSON null, not the string "null". Both formatters escape newlines to reduce log forging through injected line breaks. Custom formatter implementations must preserve the single-line contract.

This is intentionally a fixed-schema JSON encoder. Tests check representative expected output and escape handling without a third-party parser. Sensitive data masking and full exception stacks/causes will be implemented in Step 1.8. Escaping is not masking; do not log real credentials or sensitive customer data.

## Run the demo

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

The demo constructs two loggers to show independent destination/format combinations. INFO, WARN and ERROR go to console in plain text and to `logging-core/build/demo-logs/policy-service.jsonl` in JSON. DEBUG is filtered by both. The path is printed at the end. Each run appends three JSON records; deleting the demo file is optional if a fresh run is desired.

## Tests

The previous 14 tests remain. Step 1.3 adds 15 tests:

- Five JsonFormatter tests for full schema, escaping, metadata, nullable exception message and Unicode.
- Two PlainTextFormatter tests for readability and single-line safety.
- Three ConsoleAppender tests for output, non-ownership of stream, I/O failure isolation, and filter integration.
- Five FileAppender tests for UTF-8 and flush, reopening, four concurrent producers, closure/failure behavior and invalid destination.

Expected total: 29 tests defined. Verify CI and the local reports before marking the step complete. The four-producer file test checks that 200 exact records are written without loss, duplication or interleaving for one shared appender.

## Interview questions

**What is the difference between a formatter and an appender?** A formatter prepares the representation of an event; an appender delivers it to a destination. They are separate strategies.

**What SOLID principles are used?** Single Responsibility (each component does one job); Open/Closed (a new destination or format can implement the existing interface); Dependency Inversion (the logger accepts an abstraction, not a specific console or file class).

**Why not use an unprotected BufferedWriter?** Even if individual writes are synchronized internally, a log record comprises multiple calls. Appender-level locking makes the entire logical append atomic relative to other calls on the same appender.

**Why is flushing each log not sufficient for audit durability?** The operating system may buffer writes; abrupt process/host failures can lose records. Business audit events need a distinct durable design.

**Why does file logging block the application now?** The library is synchronous. The calling thread performs formatting, locking and I/O. Steps 1.6–1.7 introduce producer-consumer dispatch and bounded buffering.

**If the file appender fails, will the service fail?** For ordinary runtime sink failures, SynchronousLogger counts the failure and returns without propagating it into business logic. Startup configuration/file opening can fail explicitly. If several destinations are needed, separate failure handling is part of the managed runtime in Step 1.4.

**Why not use Jackson?** Our Phase 1 goal is understanding logging internals without external runtime dependencies. A production design should use mature existing framework encoders rather than an unrestricted hand-written serializer.

## Next

Step 1.4 — LoggerFactory, managed shared runtime, Strategy and Facade patterns, multiple destinations and shared ownership. Then custom MDC, async logging, bounded queues, masking, rotation and runtime configuration, testing and publishing via Gradle to JFrog Artifactory-compatible Maven repositories remain on the agreed roadmap.
