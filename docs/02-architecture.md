# 02 — Proposed architecture

## High-level design

Each microservice links the logging library and owns its own logger infrastructure. Collecting output is an external responsibility; applications need not call a centralized logging HTTP endpoint.

```mermaid
flowchart TD
  P[Policy service] --> PL[Library instance in policy process]
  C[Claims service] --> CL[Library instance in claims process]
  PL --> PS[JSON stdout]
  CL --> CS[JSON stdout]
  PS --> LC[Container log collector]
  CS --> LC
  LC --> SI[Splunk / Elasticsearch]
```

## Planned pipeline inside one service instance

```mermaid
flowchart TD
    A[Application thread] --> B[Logger facade]
    L[Runtime-level controller] --> F
    B --> F{Level enabled?}
    F -->|No| X[Return]
    F -->|Yes| E[Read producer metadata and MDC]
    E --> M[Allowlist, mask, bound fields and snapshot immutable event]
    M --> Q{Bounded queue}
    Q -->|Accepted| W[Background dispatcher]
    Q -->|Full| O[Overflow policy and metrics]
    W --> T[Formatter]
    T --> S[Appender: console or file]
    S --> H[File rotation or external collector]
```

This diagram shows the planned end state. Step 1.6 adds opt-in AsyncLogger and one shared LogDispatcher per runtime. Enabled events snapshot the producer's timestamp, name, exception metadata and MDC before admission into a bounded queue. A single background worker dispatches accepted events to the existing composite appender. Synchronous mode is preserved. Step 1.7 makes queue capacity, overflow policy and bounded producer wait configurable and exposes queue-depth, peak, waiting-producer and admission metrics. Step 1.8 introduces finite field sizes, an MDC allowlist, known-pattern masking and bounded exception-tree snapshots on the producer. Step 1.9 adds runtime-local default and named log-level overrides and opt-in rolling files with size/time rotation and count-based retention. Step 1.10 bounds caller shutdown waiting, reports abandoned queued events and in-flight work, and adds per-destination failure metrics. Filtering, event capture, and redaction occur on producer side before an event is enqueued. Formatting and sink I/O run on the worker in the asynchronous variant. Masking may incur CPU cost. Step 1.11 stresses the shared runtime and measures full producer-call latency, attempted/delivered throughput, drain and saturation with a comparative harness and CI smoke report.

## Planned low-level design

| Type | Responsibility |
|---|---|
| Logger | Public interface/facade (implemented in 1.1 as a contract) |
| LogLevel | Severity order (implemented in 1.1) |
| LogEvent | Immutable snapshot of time, severity, message, metadata and bounded exception details (implemented in 1.2 and extended in 1.8) |
| SynchronousLogger | Concrete logger with synchronous delivery; managed instances read the shared runtime threshold (1.2, 1.9) |
| LogEventCapture | Shared producer-side event construction for synchronous and asynchronous loggers (implemented in 1.6) |
| LoggerFactory | Resolve and reuse named loggers within one application-scoped runtime (implemented in 1.4) |
| LoggingConfiguration | Immutable startup service name, threshold and security policy (extended in 1.8) |
| LogLevelController | Atomically published default level and exact-name overrides, read before event capture (1.9) |
| CustomMDC | Thread-local immutable context map, scope restoration, Runnable/Callable/Executor propagation (implemented in 1.5) |
| LogSecurityConfiguration | Immutable security policy with allowlisted MDC keys and hard ceilings on retained field sizes (1.8) |
| SensitiveDataMasker | Apply allowlist, redact known patterns and replace oversized fields (1.8) |
| ExceptionSnapshot / ExceptionDetails | Producer-side bounded immutable stack frames, causes and suppressed exceptions (1.8) |
| LogFormatter | Strategy for JSON / plain text (implemented in 1.3) |
| Appender | Strategy for output destination; implements Consumer to integrate with the synchronous logger (implemented in 1.3) |
| CompositeAppender | Fan out to multiple destinations; own shared destination lifecycle and count failures per destination (1.4, 1.10) |
| ConsoleAppender / FileAppender | Implement destination-specific I/O with a thread-safe per-destination strategy; one file appender per target (implemented in 1.3) |
| RollingFileAppender / RollingFileConfiguration | Optional UTF-8 byte-size and UTC time-bucket rotation with archive-count retention (1.9) |
| AsyncLogger / LogDispatcher | Producer-side event capture and one shared bounded queue / background consumer per async runtime (implemented in 1.6) |
| AsyncLoggingConfiguration / OverflowPolicy | Immutable capacity, timeout and overflow strategy (DROP_NEW, BLOCK_WITH_TIMEOUT, WAIT_FOR_WARN_ERROR; implemented in 1.7) |
| AsyncQueueMetrics | Coherent point-in-time queue health, admission and dispatch outcome snapshot (1.7, 1.10); external metrics integration in Phase 2 |
| ShutdownResult / SynchronousShutdown / ShutdownSupport | Report bounded shutdown outcome; one daemon sync closer, monotonic wait budget (1.10) |
| AppenderMetrics | Safe index-based write/close outcome counters (1.10) |
| LoggingRuntime | Own factory and destinations, select sync or async mode, bounded shutdown in 1.10 |

Concurrency contract: multiple application threads may log concurrently. Capture the MDC and caller thread name on the original thread. On executor/reactive boundaries explicitly propagate and restore context, and remove request-specific state when processing ends. Never rely on the dispatcher thread's ThreadLocal for request metadata.

## Verification

The core test suite covers contracts, event isolation, sink I/O, MDC propagation, failure injection, rotation, level updates and shutdown. Step 1.11 adds eight-producer ordered-delivery, saturated-queue and shutdown-race tests, plus a separate performance harness. Timing is informational, while exact event accounting and queue bounds are assertions. See [Step 1.11](14-phase-1.11-concurrency-performance.md).

## Design patterns

- Facade: `Logger` hides I/O and queue details.
- Strategy: pluggable appenders, formatters and overflow policies.
- Factory: named loggers are obtained from a configured runtime.
- Composite: one Appender represents multiple child destinations, each receiving the same immutable event.
- Producer-consumer: bounded handoff between application and dispatcher.
- Singleton-like lifecycle: one managed runtime per configured application, rather than one global singleton across distributed processes.
- Adapter: Phase 2 integrates existing logging frameworks without replacing the independent Core Java implementation.

## Module boundary

```mermaid
flowchart LR
    Consumer --> API[logging-api]
    Consumer -. configuration .-> Core[logging-core]
    Core --> API
    Core --> JDK[Java standard library]
```

The core module depends on the API, not the reverse. Phase 2 introduces separate modules for integration and sample services. No runtime SLF4J/Log4j/Logback dependency is needed for either Phase 1 module.


## Library distribution (Step 1.12)

```mermaid
flowchart LR
    A[logging-api source] --> P[Gradle maven-publish]
    C[logging-core source] --> P
    P --> R[Maven repository: local or Artifactory]
    R --> B[Independent microservice Gradle build]
    B --> J[Core and API versioned JARs]
    J --> S[One logging runtime per service process]
```

The independent consumer declares only the core coordinate; its generated Maven POM exports the API as a compile-scope dependency at the same version. Artifact distribution is a build-time process and is not part of the runtime log-delivery pipeline. Repository credentials are external; remote publishing is opt-in and not performed by regular builds. See [Step 1.12](15-phase-1.12-publishing-consumption.md).
