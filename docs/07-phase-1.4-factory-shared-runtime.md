# 07 — Step 1.4: Factory and shared logging runtime

## What changed?

| Type | Responsibility |
|---|---|
| LoggingConfiguration | Immutable service name and minimum severity. Dynamic level configuration is Step 1.9. |
| LoggingRuntime | Application-scoped owner of the shared destination infrastructure and LoggerFactory. |
| LoggerFactory | Concurrent named logger cache; returns Logger rather than a concrete logger type. |
| CompositeAppender | Treats multiple destination appenders as one Appender, fans out one event, isolates destination failures, and coordinates close with active dispatch. |

The original Logger, SynchronousLogger, LogEvent, Appender and LogFormatter contracts remain compatible. The library still uses Core Java only.

## High-level architecture

One process owns one configured runtime in normal use. Each named logger has its own name but shares the same destinations.

```mermaid
flowchart TD
    subgraph PolicyProcess[One policy-service JVM or pod]
        C[Startup configuration] --> R[LoggingRuntime]
        R --> F[LoggerFactory]
        F -->|cached| L1[PolicyService logger]
        F -->|cached| L2[PolicyValidator logger]
        L1 --> E1[LogEvent]
        L2 --> E2[LogEvent]
        E1 --> A[Shared CompositeAppender]
        E2 --> A
        R -. owns lifecycle .-> A
        A --> S[ConsoleAppender]
        A --> D[FileAppender]
        S --> P[PlainTextFormatter + console]
        D --> J[JsonFormatter + file]
    end
    subgraph ClaimsProcess[Another microservice JVM or pod]
        RC[Independent LoggingRuntime]
    end
```

Each microservice or replica has its own cache and destinations. There is no distributed singleton and no global mutable static factory.

## Class relationships

```mermaid
classDiagram
    class Logger {
        <<interface>>
        +info(message)
        +warn(message)
        +error(message)
    }
    class LoggingConfiguration {
        <<record>>
        String serviceName
        LogLevel threshold
    }
    class LoggingRuntime {
        -LoggerFactory loggerFactory
        -CompositeAppender destinations
        +getLogger(name) Logger
        +getLoggerFactory() LoggerFactory
        +close()
    }
    class LoggerFactory {
        -ConcurrentHashMap loggers
        -Function creator
        +getLogger(name) Logger
        +getLogger(Class) Logger
    }
    class Appender {
        <<interface>>
        +append(event)
        +close()
    }
    class CompositeAppender {
        -List appenders
        -ReentrantReadWriteLock lifecycleLock
        -AtomicLong appenderFailureCount
        +append(event)
        +close()
    }
    LoggingRuntime ..> LoggingConfiguration
    LoggingRuntime *-- LoggerFactory
    LoggingRuntime *-- CompositeAppender
    LoggerFactory o-- Logger : caches
    Logger <|.. SynchronousLogger
    Appender <|.. CompositeAppender
    CompositeAppender *-- Appender : owns children
    Appender <|.. ConsoleAppender
    Appender <|.. FileAppender
    SynchronousLogger --> CompositeAppender : shared sink
```

## How the factory works

```java
LoggerFactory factory = runtime.getLoggerFactory();
Logger policy = factory.getLogger("PolicyService");
Logger same = factory.getLogger("PolicyService");
Logger validator = factory.getLogger("PolicyValidator");

// policy == same is true; policy != validator.
```

The ConcurrentHashMap's computeIfAbsent atomically obtains or creates the logger for a given name. Multiple application threads requesting the same name receive the same instance within a runtime. A class can be used as the lookup key using its fully qualified name.

The factory uses an injected Function<String, Logger> to create a logger. It does not know which concrete logger implementation is being built; the runtime selects SynchronousLogger for this milestone. This makes the creation mechanism extendable when asynchronous logging is added.

Keep names stable and low-cardinality (class or component names). Do not use a customer ID, request ID or arbitrary user input as a logger name: the cache retains instances for the runtime lifetime. Request-specific information belongs in MDC, which follows in Step 1.5.

## How an event reaches multiple destinations

```mermaid
sequenceDiagram
    participant App as Application thread
    participant Factory as LoggerFactory
    participant Log as SynchronousLogger
    participant Composite as CompositeAppender
    participant Console as ConsoleAppender
    participant File as FileAppender
    App->>Factory: getLogger("PolicyService")
    Factory-->>App: cached Logger
    App->>Log: info(message)
    Log->>Log: filter and build LogEvent
    Log->>Composite: accept(event)
    Composite->>Composite: acquire shared read lock
    Composite->>Console: append(same event)
    Console-->>Composite: return
    Composite->>File: append(same event)
    File-->>Composite: return or runtime failure
    Composite->>Composite: count failures, release read lock
    Composite-->>Log: return or sanitized summary
    Log-->>App: return (ordinary sink failures isolated)
```

The Composite implements Appender, just like the individual appenders. It maintains an immutable list of owned child appenders. Each event is created exactly once by the logger and delivered to each child in list order. There is no duplicate event construction per destination. Repeating the same appender object in the list is rejected to prevent duplicate writes and double-close.

Never pass one owned appender instance into multiple runtimes or nested composites with overlapping ownership. This constructor rejects direct duplicate references, but does not inspect arbitrary nested custom appender graphs. Own one FileAppender instance per configured path within the service.

## Failure isolation and counters

If one destination throws a RuntimeException, the composite continues to subsequent destinations. It increments its appenderFailureCount once per failed destination attempt, then reports a generic failure summary to the logger. The SynchronousLogger counts one failed sink call for the affected event (even if two destinations failed) and returns normally to the business caller.

| Counter | Meaning |
|---|---|
| runtime.getAppenderFailureCount() | Number of failed destination write attempts across all named loggers. |
| logger.getSinkFailureCount() on SynchronousLogger | Number of events whose sink threw, including partial failures and rejected after-close dispatch. |
| runtime.getCloseFailureCount() | Number of child close failures. |
| runtime.getRejectedAfterCloseCount() | Enabled dispatch attempts through existing loggers after runtime closure. |

Counters are atomic, not yet integrated with Micrometer. Errors from the JVM are not suppressed. Ordinary exceptions from child appenders are not included in diagnostic strings, to avoid recursive logging and leaking potentially sensitive messages. There is no automatic retry, and partial delivery is possible. Logging cannot guarantee that a destination which threw did not partially write an event.

## Lifecycle and thread safety

- The runtime owns the supplied appenders after successful construction. The caller must close them if construction fails before ownership is transferred.
- Call close once during application shutdown (try-with-resources in the demo). The composite attempts each child's close, even if another child's close throws a RuntimeException. It reports a generic failure summary to the closing caller after trying all children. The runtime is closed even when a child close fails; repeated close does not retry.
- A fair ReentrantReadWriteLock allows multiple concurrent dispatches but makes close exclusive. A dispatch holds the read lock while calling all children. Close waits for those active dispatches, acquires the write lock, marks the composite closed, and closes each child once.
- Child appenders must be thread-safe; the built-in FileAppender serializes whole-record writes, while ConsoleAppender coordinates writes on its PrintStream. The read lock itself does not serialize concurrent appends.
- Child callbacks must not recursively log through the same runtime or invoke its lifecycle methods; attempting to upgrade the read lock to a write lock would deadlock.
- After closure, the factory rejects new lookups, even of a previously cached logger. A lookup racing with close may already have returned a logger. A previously obtained logger remains an object; its threshold check still works, but an enabled call after closure is counted and not delivered. A disabled call returns before attempting dispatch.
- This is orderly synchronous closure, not a bounded shutdown guarantee. A stalled child append/close can block shutdown. Step 1.10 will address the asynchronous drain and timeout contract.

There is no process-wide ordering guarantee across distinct producers. Within a single fan-out call the destinations are invoked in configured order, but concurrent calls can interleave across destinations. Async queue ordering and overload behavior will be covered in subsequent steps.

## Design patterns and SOLID principles

| Pattern/principle | Where it appears |
|---|---|
| Factory | LoggerFactory creates and caches Logger objects using an injected creator function. |
| Singleton-like lifecycle | One explicitly owned LoggingRuntime per service instance; no hard-coded global singleton. Multiple runtimes can coexist in a JVM, for example in tests. |
| Facade | The application works with Logger.info/warn/error and does not need to understand formatters, files or destination fan-out. |
| Strategy | Appender and LogFormatter interfaces separate output and formatting decisions. |
| Composite | CompositeAppender conforms to the same interface as a single appender and invokes its children. |
| Dependency inversion | The factory returns Logger, and the concrete logger consumes an event via the Consumer abstraction. |
| Open/closed | Add new appenders or formatters without modifying application logging calls. |
| Single responsibility | Factory handles creation, runtime owns lifecycle, composite dispatches, formatter renders, appender writes. |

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

The demo creates one runtime with console/plain-text and file/JSON destinations. PolicyService and PolicyValidator get named logger references from a single factory. The three enabled events each reach both destinations; DEBUG is filtered out. The file is `logging-core/build/demo-logs/policy-service.jsonl` and continues appending across demo runs.

## Tests

Step 1.4 adds 13 tests to the previous 29 (42 total defined):

- Five CompositeAppender tests: input validation and duplicate prevention; defensive destination list and fan-out ordering; failure isolation with sanitized summary; close failure and idempotence; rejecting writes after closure.
- Eight LoggingRuntime tests: cache identity and runtime isolation; configuration/name validation; fan-out and filtering; concurrent same-name lookup; partial destination failure; after-close behavior; close waiting for active synchronous dispatch; two named loggers sharing an actual file destination.

Check CI and the local test reports for verified results.

## Interview Q&A

**Why not create a new FileAppender every time getLogger is called?** This would waste file handles, create competing writers, increase resource usage and complicate shutdown. Shared ownership means one file writer serves many named loggers.

**Why ConcurrentHashMap?** getLogger may be called concurrently. computeIfAbsent provides an atomic per-key lookup/creation and avoids duplicate named logger instances in one runtime.

**Is LoggerFactory a Singleton?** It is single-instance within the managed runtime, not a classic global static singleton. This avoids global state, classloader concerns and test isolation issues while allowing the normal one-runtime-per-service design.

**What if multiple appenders are configured and one fails?** The composite attempts the others and reports failure counters. A successful destination may still contain the event; there is no all-or-nothing transaction across logs.

**Why a read/write lock rather than synchronized for everything?** Multiple producers can enter the read side concurrently. The exclusive write side coordinates lifecycle closure. The destination itself handles synchronization for its I/O. This is a correctness-oriented baseline; benchmark its overhead later.

**Can this asynchronous queue be full?** There is no queue yet. Steps 1.6 and 1.7 introduce bounded producer-consumer dispatch and backpressure. Current logging still blocks on synchronous I/O.

**How will multiple microservices share this library?** Each service embeds the same versioned JAR but creates its own runtime and configuration. Central log aggregation comes later. Step 1.12 publishes the JARs to a Maven-format repository such as JFrog Artifactory.

## Next

Step 1.5 — CustomMDC with ThreadLocal, context snapshotting, request cleanup and explicit propagation across executor threads.
