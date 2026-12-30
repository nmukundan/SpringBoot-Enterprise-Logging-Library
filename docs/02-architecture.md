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
    B --> F{Level enabled?}
    F -->|No| X[Return]
    F -->|Yes| E[Snapshot immutable event and MDC]
    E --> M[Allowlist and mask sensitive data]
    M --> Q{Bounded queue}
    Q -->|Accepted| W[Background dispatcher]
    Q -->|Full| O[Overflow policy and metrics]
    W --> T[Formatter]
    T --> S[Appender: console or file]
    S --> H[File rotation or external collector]
```

This diagram shows the planned end state. Step 1.5 adds CustomMDC, per-thread immutable context maps, scoped cleanup and explicit executor propagation. Each enabled log event captures the producer's context before synchronous fan-out through the managed runtime and cached loggers to console/file appenders. Queueing, masking, rotation and bounded shutdown remain later steps. Filtering, event capture, and redaction occur on producer side before an event is enqueued. Formatting and sink I/O run on the worker in the asynchronous variant. Masking may incur CPU cost and needs limits and measurement.

## Planned low-level design

| Type | Responsibility |
|---|---|
| Logger | Public interface/facade (implemented in 1.1 as a contract) |
| LogLevel | Severity order (implemented in 1.1) |
| LogEvent | Immutable snapshot of time, severity, message, metadata and basic exception details (implemented in 1.2); size limits follow |
| SynchronousLogger | Concrete logger with fixed threshold and synchronous event delivery (implemented in 1.2) |
| LoggerFactory | Resolve and reuse named loggers within one application-scoped runtime (implemented in 1.4) |
| LoggingConfiguration | Immutable service name and threshold (implemented in 1.4); dynamic access follows in 1.9 |
| CustomMDC | Thread-local immutable context map, scope restoration, Runnable/Callable/Executor propagation (implemented in 1.5) |
| SensitiveDataMasker | Apply allowlist and redact configured patterns |
| LogFormatter | Strategy for JSON / plain text (implemented in 1.3) |
| Appender | Strategy for output destination; implements Consumer to integrate with the synchronous logger (implemented in 1.3) |
| CompositeAppender | Fan out to multiple destinations; own shared destination lifecycle and count failures (implemented in 1.4) |
| ConsoleAppender / FileAppender | Implement destination-specific I/O with a thread-safe per-destination strategy; one file appender per target (implemented in 1.3) |
| AsyncLogger / LogDispatcher | Produce and consume events through bounded queue |
| OverflowPolicy | Explicit behavior when queue is full |
| LoggingMetrics | Thread-safe health counters |
| LoggingRuntime | Own factory and shared synchronous destinations, expose close and failure counters (implemented in 1.4); async drain and timeout follow |

Concurrency contract: multiple application threads may log concurrently. Capture the MDC and caller thread name on the original thread. On executor/reactive boundaries explicitly propagate and restore context, and remove request-specific state when processing ends. Never rely on the dispatcher thread's ThreadLocal for request metadata.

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
