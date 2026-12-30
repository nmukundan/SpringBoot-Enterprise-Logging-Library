# 13 — Step 1.10: Failure isolation and graceful bounded shutdown

## Problem

Logging is diagnostic infrastructure. A disk write, formatter, destination or resource-close failure must not cause an ordinary business call to fail. A service also needs a shutdown deadline; waiting forever for a blocked appender can prevent a graceful deployment or container stop.

## 1. Failure isolation

```mermaid
flowchart LR
    E[One immutable event] --> C[CompositeAppender]
    C --> A[Destination 0 fails]
    C --> B[Destination 1 succeeds]
    C --> D[Destination 2 succeeds]
    A --> M[Safe per-destination counters]
    B --> M
    D --> M
    C --> S[Sanitized failure summary]
    S --> R[Logger or dispatcher counts failed event]
```

CompositeAppender already attempted all children for ordinary RuntimeException failures. Step 1.10 adds immutable AppenderMetrics snapshots for each zero-based configured destination index: append attempts, successes, failures, close attempts and close failures. The aggregate counters remain compatible. An event can succeed at one destination and fail at another; one failed dispatch is not the same as one totally lost log. There are no automatic retries, no raw exception diagnostics and no fallback through the same logger. A later call can succeed normally. A slow or stuck destination can delay other destinations in this single-consumer design; exception isolation is not latency isolation. Use a separate asynchronous runtime or external collector where independent latency/failure domains are needed. Custom appenders should use bounded I/O timeouts.

Read metrics from trusted monitoring code:

```java
List<AppenderMetrics> perDestination = runtime.getAppenderMetrics();
long failedAttempts = runtime.getAppenderFailureCount();
long failedDispatches = runtime.getDispatchFailureCount();
```

Destination metrics are independently sampled atomic counters; stable after termination but not a transactional cross-destination snapshot under concurrency. They contain no event details or exception messages. Recursion within the same runtime is rejected: a synchronous composite detects re-entry by the same reader thread; the async worker rejects enqueueing back to itself. This guard is not a general detector of cycles across separate runtimes or user-created threads. Appenders must not invoke the runtime's own shutdown during callbacks.

A fatal Error (e.g. a serious JVM error) differs from an ordinary destination exception. It is recorded when possible, not swallowed to continue dispatch. On async fatal exit the worker stops accepting work, counts the in-flight dispatch as failed, abandons queued events and attempts resource closure. The owned background thread's uncaught exception handler records a fatal flag rather than printing raw error text. A synchronous application thread's Error still propagates; the runtime must not pretend it can recover safely. A fatal Error during child closure may prevent later closures. JVM-level failures can prevent metrics or cleanup from being recorded at all.

## 2. Graceful bounded shutdown

```mermaid
flowchart TD
    A[shutdown(timeout)] --> B[Stop admission and wake waiting producers]
    B --> C{Mode}
    C -->|Async| W[Worker drains queue then closes appenders]
    C -->|Sync| S[Daemon closer waits for active writes then closes appenders]
    W --> J{Terminated before deadline?}
    S --> J
    J -->|Yes| R[Return shutdown result]
    J -->|No, async| D[Discard still-pending events and count abandonment]
    J -->|No, sync| E[Leave existing business writes alone]
    D --> T[Return timed-out result with in-flight count]
    E --> T
    T --> F[Background work may eventually finish safely]
```

New API:

```java
ShutdownResult result = runtime.shutdown(Duration.ofSeconds(2));
if (result.timedOut()) {
    // Export safe metrics to monitoring. Do not recursively log here.
    System.err.println("Logging shutdown timed out; abandoned="
            + result.abandonedCount() + "; in-flight=" + result.inFlightCount());
}
```

- The deadline is a maximum requested **wait** using System.nanoTime and timed join, not a hard real-time guarantee against JVM scheduling delay. The shutdown caller does not wait indefinitely for a sink callback.
- shutdown(Duration) validates non-negative, nanosecond-representable durations before stopping admission. ZERO requests immediate shutdown without waiting. Interruptions to the caller are remembered and restored; they do not extend the wait.
- isClosed() means admission is stopped, not that every resource is already closed. ShutdownResult.terminated() says the owned worker/closer has finished; timedOut() says the wait budget expired (termination may race that observation). New factory lookups and configuration changes reject after stop. Existing enabled logger calls are counted as rejected. Disabled calls remain filtered.
- Async: stop acceptance under the admission lock, wake blocked producers and the worker, drain FIFO, close destinations on the worker. If the deadline expires, count and discard only entries still in the queue; never double-count the in-flight record. The worker may finish its current dispatch and close later. A timeout deliberately does not interrupt arbitrary appender I/O or call close concurrently with append; interrupts may themselves trigger blocking I/O cleanup or partial writes. No Thread.stop, no unsafe forced kill.
- Sync: stop acceptance immediately, initiate one daemon resource-closer that waits for previously accepted writes and closes children once. No queued events exist, and business threads are never interrupted by the logging runtime. A late call is rejected promptly, even while close is blocked.
- Multiple callers share the same stopped runtime and lifecycle owner. The first expired async deadline abandons pending entries; later calls may wait again and observe eventual termination, but cannot restore abandoned events or reopen the runtime.
- The default close() used by try-with-resources waits at most five seconds. It throws a sanitized IllegalStateException on timeout and reports a finished fatal background failure or ordinary child-close failure once. shutdown(Duration) returns the result rather than throwing for these operational outcomes. Invalid arguments and reentrant lifecycle calls still throw programming/configuration exceptions.
- Runtime does not register an automatic JVM shutdown hook. The consuming service owns its lifecycle and should call shutdown after stopping request intake, within the service/container termination grace period. Hooks/lifecycle integration are Phase 2. Daemon threads do not keep the process alive; an uncooperative appender may never finish and abrupt process termination can lose logs.

## 3. Metrics and loss semantics

For the async runtime, the admission lock protects this accounting identity at snapshot time:

```text
enqueuedCount =
    successfulDispatchCount + dispatchFailureCount + abandonedCount
    + queueDepth + inFlightCount
```

successfulDispatchCount means all configured appenders returned normally, not fsync/durable storage. dispatchFailureCount includes partially failed fan-out and fatal in-flight dispatch. abandonedCount counts accepted records removed without dispatch due to deadline or fatal exit. inFlightCount is zero or one for async; sync may have multiple concurrent writes. Queue depth excludes the in-flight event. Overflow drops, admission wait timeouts, interruptions and rejected-after-close calls are separate pre-admission outcomes, not counted again as abandoned.

ShutdownResult reports terminated, timedOut, fatalBackgroundFailure, abandonedCount, inFlightCount, appenderFailureCount and closeFailureCount. completedSuccessfully is a lifecycle indicator (terminated within budget with no fatal flag, abandonment, remaining in-flight writes or close failures). It does not mean every historical logging attempt was delivered: inspect dispatch, overflow and destination counts separately. In-flight writes can complete or fail after a timed-out result; metrics can evolve until termination.

## 4. Test and demo

```bash
./gradlew clean build
./gradlew :logging-core:shutdownDemo
```

First example: a failing destination does not prevent the healthy console destination from writing. Destination counters identify the failed index. Second example: one blocked in-flight log and two queued events are accepted; a 100ms deadline returns timedOut=true, abandonedCount=2, inFlightCount=1. After releasing the demo gate, a subsequent shutdown observes termination with the same abandonment count. No real secrets are logged.

Tests use latches and futures to verify normal drain, queue accounting, stalled writes and closes, late-call rejection, ordinary/fatal failure reporting, recursion guards, invalid deadlines, interruption preservation and one-time concurrent resource closure.

## Interview Q&A

**What if the file appender fails?** Count the failed destination attempt, continue independent destination attempts for ordinary errors, and isolate the failure from normal business logic. Use monitoring to alert; no recursive retries.

**Why not kill the dispatcher on timeout?** A thread might be holding a lock or writing a file. Forced termination can corrupt state. Stop admission, release pending queue memory, report incomplete work and let the daemon finish safely if possible.

**Why keep successful, failed and abandoned counters separate?** An admitted event can reach all sinks, fail partially, still be in flight, or be discarded before dispatch. These different outcomes require different remediation.

**Can graceful shutdown guarantee zero log loss?** No. Finite deadlines, full queues, failures and abrupt process termination can lose diagnostic logs. Use a durable audit pipeline for records with strict reliability requirements.

## Next

Step 1.11 — concurrency, performance and overload testing.
