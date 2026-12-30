# 09 — Step 1.6: Asynchronous producer-consumer logging

## What changed?

| Class | Responsibility |
|---|---|
| AsyncLogger | Implements Logger, checks severity, captures the immutable event on the producer and enqueues it |
| LogEventCapture | Shared event construction for synchronous and asynchronous loggers; captures producer timestamp, thread name, MDC and exception metadata |
| LogDispatcher | Owns a bounded BlockingQueue and one background consumer thread; attempts delivery to the CompositeAppender |
| LoggingRuntime | Selects synchronous or asynchronous mode and owns the dispatcher/destination lifecycle |
| AsyncLoggingDemo | Shows producer thread names and actual dispatcher thread names separately |

The public Logger API, existing synchronous constructors, appenders, formatter strategies and CustomMDC remain compatible. No external runtime libraries are added.

## Synchronous versus asynchronous

```mermaid
flowchart LR
    subgraph Sync[Synchronous mode]
      A[Application thread] --> B[Capture LogEvent]
      B --> C[Format and write on same thread]
      C --> D[Return to application]
    end
    subgraph Async[Asynchronous mode]
      P[Application threads] --> E[Capture LogEvent]
      E --> Q[Bounded queue offer]
      Q --> R[Return to application]
      Q --> W[One logging worker]
      W --> I[Format and write on logging worker]
    end
```

A synchronous log method returns after the appender attempt. An asynchronous log method returns after admission or the baseline drop/rejection decision, not necessarily after I/O. Asynchronous logging is not an assertion of guaranteed lower latency: producers still perform formatting-independent event capture, allocate objects, acquire short admission/queue locks and may contend under load. Benchmark the actual effects in Step 1.11.

## How to opt in

```java
try (LoggingRuntime runtime = LoggingRuntime.asynchronous(
        new LoggingConfiguration("policy-service", LogLevel.INFO),
        List.of(new ConsoleAppender(new PlainTextFormatter())))) {
    Logger logger = runtime.getLogger("PolicyService");
    logger.info("Creating policy");
}
```

The original new LoggingRuntime(configuration, appenders) constructor remains synchronous. The factory still returns the Logger interface and creates a cached named logger; only the runtime selects the implementation. In async mode every named logger in a runtime uses the same dispatcher and queue, not a separate worker per class or event.

## Producer-consumer design

```mermaid
flowchart TD
    A[Application thread 1] --> L1[AsyncLogger: PolicyService]
    B[Application thread 2] --> L2[AsyncLogger: PolicyValidator]
    L1 --> F[Filter and capture immutable event]
    L2 --> F
    F --> Q["ArrayBlockingQueue (10,000 pending events by default)"]
    Q --> W[Single LogDispatcher consumer]
    Q -. full .-> Drop[Drop newest event and increment counter]
    W --> C[CompositeAppender]
    C --> S[ConsoleAppender / Formatter]
    C --> T[FileAppender / Formatter]
```

Producer: the application thread invokes Logger.info, which delegates to AsyncLogger.log. It checks the level first. Disabled events do not allocate an event or inspect exception metadata. Enabled calls create an immutable LogEvent and offer it to the shared queue. 

The queue is an ArrayBlockingQueue: a fixed-size, thread-safe FIFO structure based on an array. Capacity is fixed at 10,000 pending events for the public async factory at this milestone. For education and tests, a package-scoped factory can use a smaller capacity. The actual worker uses poll with a short 100 ms timeout rather than take, so it can observe the stop flag when no events are pending. It does not busy-spin while waiting.

Consumer: the dispatcher worker takes the next admitted event, invokes the shared CompositeAppender, and repeats. Formatting and console/file I/O happen on this worker, not on the business thread. The single consumer preserves FIFO order of **queue admissions** within this runtime. It does not establish absolute ordering by timestamp across concurrent producers: two threads can capture events in one order and acquire queue admission in another.

The admission lock makes closing and enqueue admission mutually exclusive. It is held only around the accepting flag, queue offer and counters, not around I/O or thread join. ArrayBlockingQueue handles its own synchronization and safe publication of enqueued events to the consumer. The queue and captured event are not an ExecutorService task queue; this is a dedicated producer-consumer thread.

## Baseline queue size and overload

We deliberately do not introduce an unbounded queue even for the initial async milestone. A slow appender could otherwise allow memory to grow indefinitely. A finite event-count capacity is necessary but is not a complete byte limit: message and MDC sizes remain unrestricted in this educational milestone. Step 1.8 will address bounded event and exception data in addition to masking.

The fixed baseline behavior is:

- queue.offer(event) succeeds immediately when a slot is available.
- When full, it returns false, and the dispatcher counts a drop of the newest event. The producer never waits for a free queue slot or performs a synchronous fallback. This can drop ERROR logs as well as INFO logs.
- Once close starts, further enabled events are rejected and counted separately.
- Accepted means admitted to the in-memory queue, not successfully written or durable.

Step 1.7 implements configurable queue capacity, explicit overflow policies/backpressure and richer queue metrics. Do not confuse the baseline drop-new strategy with a reliable audit trail.

## MDC in an asynchronous logging library

```mermaid
sequenceDiagram
    participant Producer as Request / app worker
    participant MDC as Producer CustomMDC
    participant Log as AsyncLogger
    participant Queue as BlockingQueue
    participant Worker as LogDispatcher thread
    participant Sinks as CompositeAppender
    Producer->>MDC: withContext(requestId, correlationId)
    Producer->>Log: info(message)
    Log->>Log: level check
    Log->>MDC: snapshot()
    MDC-->>Log: immutable context
    Log->>Log: create LogEvent (producer thread name and timestamp)
    Log->>Queue: offer(event)
    Log-->>Producer: return
    Producer->>MDC: close scope, restore
    Queue-->>Worker: poll returns captured event
    Worker->>Sinks: append(event)
    Sinks->>Sinks: format using event.context
```

The producer MDC map is captured before the queue handoff. The event may be printed much later, after the request scope closes, but still contains the original IDs. The logging thread does **not** call CustomMDC.snapshot for that request or install the producer's context. It simply reads the immutable event.

There are two distinct thread handoffs:

1. Application thread to application executor worker: use CustomMDC.wrap, wrapCallable or the contextual executor if the worker should inherit the submitting request context.
2. Application producer to logging dispatcher: the library automatically includes the producer's snapshot in LogEvent. No application-level CustomMDC.wrap is required for the logging dispatcher.

Even though a log line displays thread="main" or thread="pool-1-thread-1", that is the **producer's** thread name, not the thread that writes the file. The demo prints both producer and actual dispatch thread so the distinction is visible.

## Lifecycle and failure handling

The runtime creates one daemon worker per asynchronous runtime. It uses a dedicated thread with inheritable thread locals disabled. Explicit closure is required; daemon status prevents a forgotten runtime from keeping the JVM alive but abrupt process exit may lose queued events.

On orderly runtime.close():

1. Stop accepting events under the admission lock.
2. Worker continues polling/draining already accepted entries.
3. After the queue is empty, the worker closes the owned shared composite appender exactly once.
4. The closing caller joins the worker outside the admission lock. If interrupted, it preserves the interrupt status after waiting for the drain.
5. No new logger lookups are allowed; existing logger enabled calls are rejected and counted.

In this milestone close can wait indefinitely for a stalled appender. Bounded shutdown time, forced termination/loss semantics and advanced lifecycle failure handling remain Step 1.10. Do not invoke runtime.close from a child appender or log recursively through its owning runtime. One slow destination stalls the entire single consumer; future throughput and fault-isolation considerations are part of the production design.

CompositeAppender already attempts independent destinations and reports a sanitized failure summary. The dispatcher catches ordinary RuntimeExceptions per event, increments its event-dispatch-failure count, and continues to the next event. No automatic retry or durable delivery guarantee. A fatal JVM error is not suppressed; a worker that exits unexpectedly stops admission and clears any remaining queued events, counting those pending records as abandoned. This counter does not account for an in-flight event that failed catastrophically or a hard process crash.

| Runtime metric | Meaning |
|---|---|
| getEnqueuedCount() | Events admitted to the async queue |
| getDroppedFullCount() | New events rejected because the queue was full |
| getRejectedAfterCloseCount() | Enabled dispatches rejected after stop |
| getDispatchFailureCount() | Async events for which the destination fan-out threw a RuntimeException |
| getAppenderFailureCount() | Individual failed destination-write attempts (may exceed dispatch failure count) |
| getCloseFailureCount() | Child appender close failures |
| getAbandonedCount() | Pending async queue entries discarded on unexpected worker exit; not a comprehensive loss guarantee |

The async-only counters are zero on synchronous runtimes. Counters are atomic but not one globally consistent snapshot during concurrency. Full queue metrics and policies follow in Step 1.7; Micrometer integration is Phase 2.

## Run both demos

Git Bash:

```bash
./gradlew clean build
./gradlew :logging-core:demo
./gradlew :logging-core:asyncDemo
```

Windows PowerShell:

```powershell
.\gradlew.bat clean build
.\gradlew.bat :logging-core:demo
.\gradlew.bat :logging-core:asyncDemo
```

The existing demo is unchanged. The new demo uses the same synthetic request IDs, one wrapped application executor task, and a second unrelated worker task without request context. It reports the actual logging worker separately from the producer metadata. Example (line order relative to the producer's status print may vary):

```text
Dispatch thread=enterprise-log-dispatcher-1 | producer thread=main
... [INFO] ... thread="main" ... context={"correlationId":"CORR-1001","requestId":"REQ-1001"}
Dispatch thread=enterprise-log-dispatcher-1 | producer thread=pool-1-thread-1
... [WARN] ... thread="pool-1-thread-1" ... context={"correlationId":"CORR-1001","requestId":"REQ-1001"}
...
Enqueued=4, dropped=0, dispatch failures=0
```

The unrelated background task has context={}. The asynchronous JSON records are appended to `logging-core/build/demo-logs/policy-service-async.jsonl`. The demo closes the runtime before reporting final totals, so the queue has been drained.

## Tests

12 new JUnit tests (69 total defined):

- Original synchronous compatibility and cached async logger type.
- Demonstrate producer returned while appender is deliberately blocked.
- Verify producer-side time, thread, immutable MDC and exception metadata with a blocked consumer.
- Verify one shared consumer, FIFO admission order and same immutable event fan-out.
- Verify early filtering before queue/event work.
- Verify ordinary appender failure isolation and continued consumption.
- Verify orderly queue drain, child-close ownership and late rejection.
- Force queue saturation with capacity 2 and verify a non-waiting drop.
- Exercise 200 events across four producers without loss/duplication when capacity is sufficient.
- Verify partial close failure and idempotent resource closure.
- Verify close preserves caller interrupt status after drain.
- Validate nonpositive capacity before starting a worker.

These are correctness-oriented tests, not proof of target latency, throughput or crash durability. Inspect CI and local Gradle reports for actual test results.

## Interview Q&A

**Why asynchronous logging?** Separate slow output I/O from the business thread, usually reducing request latency and allowing a dedicated worker to own output.

**Why not an unbounded queue?** Sustained producer throughput beyond sink throughput can accumulate an unlimited number of events, leading to memory exhaustion. Bound the queue, limit event sizes and define what happens at saturation.

**Is offer the same as put?** No. offer without a timeout returns false when full; put waits for space, adding backpressure but potentially delaying business work. Poll with a timeout waits for work briefly and returns null if no event arrives.

**Why only one logging worker per runtime?** It avoids creating one thread per logger and gives predictable FIFO consumption of accepted events. Multiple workers can improve throughput for independent destinations but complicate ordering, concurrency and resource management.

**Does passing an event across a queue require MDC on the logging worker?** No. Capture the producer's immutable MDC snapshot at event construction. The worker renders it from the event.

**Will asynchronous logging guarantee every log is saved?** No. Queue overflow, destination errors, worker termination or process crash can cause loss. This is diagnostic logging; regulated audit records require a durable, separate design.

**What is the difference between Phase 1.6 and 1.7?** Phase 1.6 establishes the producer-consumer architecture with a safe bounded baseline and a simple drop-new rule. Phase 1.7 expands configurable capacity, overflow/backpressure choices and operational metrics.

## Next

Step 1.7 — bounded queue configuration, backpressure, overflow policies and counters. The remaining roadmap is unchanged.
