# 08 — Step 1.5: Custom MDC

## What is MDC?

Mapped Diagnostic Context is a key-value store for request-specific logging metadata. Rather than pass requestId and correlationId through every method or add them manually to every log statement, set the context at the request boundary and let the logger capture it automatically.

The library's public API now exposes `CustomMDC`. It is implemented entirely with Java ThreadLocal, immutable maps and standard JDK concurrency interfaces, with no SLF4J, Log4j, Logback or Spring.

## API

| Method | Responsibility |
|---|---|
| put(key, value) | Add or override a key for the current thread |
| get(key) | Read one key; absent key returns null |
| remove(key) | Remove a key; remove the ThreadLocal map when empty |
| clear() | Remove all context from the current thread |
| snapshot() | Return a stable, immutable Map of the thread's current context |
| setContextMap(map) | Replace context with a defensive immutable copy |
| withContext(map) | Temporarily replace all context and restore the previous map on scope close |
| withValue(key, value) | Temporarily add or override one key, preserving the others |
| wrap(Runnable) | Capture context when wrapping a task, install and restore it when run |
| wrapCallable(Callable) | Same propagation for a result-returning or throwing task |
| contextualExecutor(Executor) | Decorate an existing executor to capture the submitting thread's context at each execute call |

Null keys/values and blank keys are rejected. Context is local to the current thread (and library classloader), not a separate map for each named logger or runtime. A context value is a string, not a mutable customer object. Prefer low-cardinality safe keys such as requestId, correlationId and traceId; do not put raw tokens, credentials, SSNs or sensitive customer information in MDC. Configurable allowlisting, masking and size limits will be addressed in subsequent milestones.

## Basic request handling

Without MDC, business code would need to repeatedly put the request ID in each log message. With MDC:

```java
try (CustomMDC.Scope ignored = CustomMDC.withContext(Map.of(
        "requestId", "REQ-1001",
        "correlationId", "CORR-1001"))) {
    policyLogger.info("Creating policy");
    validatorLogger.info("Validating policy");
    policyLogger.info("Saving policy");
}
```

Both named loggers capture the context automatically. Scope.close restores the exact preceding context, including any enclosing scope's values. At a top-level request boundary, ensure the worker begins and ends with a clean context; an HTTP filter can establish the scope and clear request state in finally. There is no automatic HTTP filter or distributed header propagation in Phase 1. The real microservice integration in Phase 2 will cover generating/validating IDs and forwarding trace context.

For nested operations use withValue when you want to retain the existing map:

```java
try (CustomMDC.Scope ignored = CustomMDC.withValue("operation", "validate")) {
    validatorLogger.info("Validating policy");
}
```

Use scopes in reverse creation order on the thread that opened them, preferably via try-with-resources. The implementation rejects cross-thread closure and makes same-thread repeated close harmless; it does not enforce LIFO order at runtime. Manual out-of-order close is incorrect because it can restore stale state. The scope restores even when business logic throws.

## ThreadLocal and immutable snapshots

```mermaid
flowchart TB
    subgraph ThreadA[Application thread A]
      TA[ThreadLocal entry] --> MA["Immutable Map: requestId=REQ-1"]
      MA --> EA["LogEvent context: REQ-1"]
    end
    subgraph ThreadB[Application thread B]
      TB[ThreadLocal entry] --> MB["Immutable Map: requestId=REQ-2"]
      MB --> EB["LogEvent context: REQ-2"]
    end
    EA --> Sink[Shared runtime / composite appender]
    EB --> Sink
```

The static ThreadLocal is a key through which each thread gets its own map; using a static field does not make the map global to all threads. The current map is immutable. On put/remove the implementation creates a new map (copy-on-write) and sets it only for the current thread. Snapshot reads an immutable map, so it needs no global lock and remains unchanged after subsequent put, remove or clear. Copy-on-write has allocation cost per update; the expectation is a small set of context keys. Measure and enforce limits in the later performance and security steps.

SynchronousLogger checks the configured level first, and then calls CustomMDC.snapshot before creating LogEvent. The LogEvent constructor also defensively copies the map. An event remains stable after the producer changes or clears the context. The formatters implemented in Phase 1.3 already know how to render the context map.

```mermaid
sequenceDiagram
    participant Request as Request thread
    participant MDC as CustomMDC / ThreadLocal
    participant Logger as SynchronousLogger
    participant Event as LogEvent
    participant Output as CompositeAppender
    Request->>MDC: withContext(requestId, correlationId)
    Request->>Logger: info(message)
    Logger->>Logger: isEnabled(INFO)
    Logger->>MDC: snapshot()
    MDC-->>Logger: immutable context map
    Logger->>Event: capture metadata and context
    Logger->>Output: deliver immutable event
    Output-->>Request: synchronous completion
    Request->>MDC: close scope, restore previous context
```

The next step's asynchronous logger must also capture this context on the producing thread before putting the event into the queue. The logging consumer must use LogEvent.context rather than reading its own ThreadLocal.

## How context propagates through a thread pool

ThreadLocal does not automatically copy context across ExecutorService threads. A pool's workers are long-lived and reused, making InheritableThreadLocal inappropriate for per-submission propagation. Plain submit has no propagation; if a task writes thread-local state without cleanup, the following task could observe it.

```java
try (CustomMDC.Scope ignored = CustomMDC.withContext(
        Map.of("requestId", "REQ-1001", "correlationId", "CORR-1001"))) {
    policyLogger.info("Creating policy");
    Future<?> future = executor.submit(CustomMDC.wrap(() ->
            validatorLogger.info("Validating policy in worker")));
    future.get();
}
```

```mermaid
sequenceDiagram
    participant Producer as Request thread
    participant Wrapper as Wrapped Runnable
    participant Worker as Pool worker
    participant Logger as Logger
    Producer->>Wrapper: wrap(task), snapshot REQ-1001
    Producer->>Worker: submit wrapped task
    Worker->>Worker: save prior worker context
    Worker->>Worker: replace context with REQ-1001
    Worker->>Logger: info(message)
    Logger-->>Worker: event built with REQ-1001
    Note over Worker: finally / scope close
    Worker->>Worker: restore prior context (usually empty)
    Producer->>Worker: later unrelated task
    Worker->>Logger: info(message)
    Logger-->>Worker: no prior request ID leaked
```

The captured map is immutable, so the parent's later modifications cannot affect the wrapped task. A task may modify its temporary map; those modifications do not change the captured or parent's map. The wrapper restores the worker's prior map even if the task throws. An empty captured map temporarily clears a nonempty worker context instead of accidentally merging stale keys. Normally a worker starts without request context, but intentionally existing enclosing context is restored rather than indiscriminately erased.

Use `wrapCallable` for tasks that return a value or throw checked exceptions. For APIs accepting an Executor, use the decorator:

```java
Executor contextual = CustomMDC.contextualExecutor(executorService);
CompletableFuture<String> result = CompletableFuture.supplyAsync(
        () -> CustomMDC.get("correlationId"), contextual);
```

The decorator captures the context of the thread that calls execute, at each submission. In a future chain that thread might be a completion thread, not the original request thread; establish or explicitly capture the appropriate context at the real submission boundary. This decorator does not own or shut down the delegate executor. It does not automatically propagate to other processes, reactive context, arbitrary unmanaged threads or network calls.

## Demo

Git Bash:

```bash
./gradlew clean build
./gradlew :logging-core:demo
```

PowerShell:

```powershell
.\gradlew.bat clean build
.\gradlew.bat :logging-core:demo
```

The demo uses synthetic IDs. Two named loggers share console/plain-text and file/JSON appenders. The request starts on the main thread, executes validation in a single-thread executor through an MDC wrapper, and logs a synthetic failure back on the main thread. A subsequent unrelated task runs on the same executor without the earlier request's context. DEBUG is filtered. Output contains three correlated events and one context-free event in both destinations (timestamps/thread names vary). JSON logs are appended to `logging-core/build/demo-logs/policy-service.jsonl`.

Example JSON event:

```json
{"timestamp":"2025-01-01T12:00:00Z","level":"WARN","service":"policy-service","logger":"PolicyValidator","thread":"pool-1-thread-1","message":"Policy validation took longer than expected","context":{"correlationId":"CORR-1001","requestId":"REQ-1001"},"exception":null}
```

The unrelated background event has `"context":{}`. No secret-bearing or actual customer values are used in this demo.

## Testing

15 new JUnit tests (57 total defined):

- 11 CustomMDCTest cases: basic operations and clearing, defensive immutable snapshots, invalid inputs, nested scope restoration, restoration on exception, simultaneous thread isolation, deliberately unwrapped executor submission, wrapped Runnable restoration, Callable result/exception handling, executor decorator per-submission capture including empty context, and owner-thread/duplicate-close protection.
- 4 MdcLoggingTest cases: immutable log event snapshots, correlated multi-logger and worker events mirrored to both destinations with no leakage, 100 concurrent requests over four reused threads, and JSON/plain text rendering with disabled-event filtering.

Run CI and the local Gradle report to verify the actual results. The basic concurrency test is for correctness, not a performance benchmark.

## Interview Q&A

**What is MDC used for?** Add request/correlation identifiers to all events generated by a request, making distributed troubleshooting easier without passing identifiers through every logging method.

**What is ThreadLocal?** A mechanism for associating a value with each thread. Multiple threads can access the same ThreadLocal object but see their own independent values.

**Why must MDC be removed or restored?** Thread-pool workers are reused. If a completed request leaves its context on a worker, the next request can be incorrectly attributed, and sensitive context can be retained unnecessarily.

**Does MDC automatically propagate to executor workers?** No. Capture on the submitting thread and install/restore on execution. The wrapper or executor decorator does that explicitly.

**How does MDC work with async logging?** Capture immutable context on the producer thread before enqueueing; the dispatcher thread's ThreadLocal is not the request thread's context.

**Why an immutable map rather than ConcurrentHashMap for context?** Each thread owns its current context. An immutable map snapshot is safe to pass between threads, and operations replace the map rather than racing to mutate it. The logger factory's ConcurrentHashMap solves a different problem: many threads accessing one shared registry.

**Is correlationId the same as requestId?** Not necessarily. A request ID can identify one service request or hop, whereas a correlation ID connects related work across services. Distributed traceId/spanId propagation is a separate concern and comes in Phase 2.

**Is MDC automatically masking sensitive data?** No. MDC only manages and propagates metadata. We will add allowlisting and redaction in Step 1.8. Avoid including sensitive fields at the source.

## Next

Step 1.6 — producer-consumer asynchronous logging, a background dispatcher and producer-side context capture. Step 1.7 then expands queue capacity, explicit overflow/backpressure policies and counters. All agreed remaining milestones, including Artifactory publishing, remain in the roadmap.
