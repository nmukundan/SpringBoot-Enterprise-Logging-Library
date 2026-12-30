# 10 — Step 1.7: Bounded queues, backpressure and overflow

## What changed?

Phase 1.6 introduced asynchronous logging with a fixed 10,000-event queue and a fixed drop-new rule. Phase 1.7 makes capacity and overflow policy configurable, adds bounded producer waiting, and exposes operational metrics.

| Type | Responsibility |
|---|---|
| AsyncLoggingConfiguration | Immutable queue capacity, overflow policy and maximum backpressure wait |
| OverflowPolicy | DROP_NEW, BLOCK_WITH_TIMEOUT, WAIT_FOR_WARN_ERROR |
| AsyncQueueMetrics | Immutable point-in-time snapshot of queue depth, peak, waiters and outcomes |
| LogDispatcher | Thread-safe admission, bounded waiting and consumption, coordinated by lock and conditions |
| OverflowDemo | Deterministically force queue saturation and compare policies |

The existing synchronous constructor and default async factory stay compatible. Default async capacity remains 10,000, with DROP_NEW. No external logging libraries are introduced.

## Why bounded queues and backpressure?

If producers generate 5,000 events per second and the sink drains 3,000 events per second, the backlog grows by 2,000 per second while those rates persist. Starting empty, a 10,000-slot queue would fill in about five seconds, ignoring scheduling variations and in-flight work. A larger buffer absorbs bursts, not sustained overload.

Unbounded queues could accumulate events until memory exhaustion. Blocking a producer propagates pressure to the application, but may increase request latency. Dropping diagnostic events protects business responsiveness while sacrificing some observability. The library needs an explicit trade-off, not a hidden failure.

The queue capacity limits **pending event count**, not total bytes or number of producers. The in-flight event and events retained by waiting producer threads are outside the queue. Bound request concurrency, message/context/exception sizes and memory budgets separately. Step 1.8 adds secure masking and event-data limits; Step 1.11 measures performance.

## Configuration

```java
AsyncLoggingConfiguration async = new AsyncLoggingConfiguration(
        1_000,
        OverflowPolicy.WAIT_FOR_WARN_ERROR,
        Duration.ofMillis(50));

try (LoggingRuntime runtime = LoggingRuntime.asynchronous(
        new LoggingConfiguration("policy-service", LogLevel.INFO),
        List.of(new ConsoleAppender(new JsonFormatter())),
        async)) {
    Logger logger = runtime.getLogger("PolicyService");
    logger.info("Creating policy");
    AsyncQueueMetrics metrics = runtime.getAsyncQueueMetrics();
}
```

Valid capacity is positive. DROP_NEW requires a zero wait. Waiting policies require a positive Duration representable in nanoseconds. Use a small timeout consistent with the application's latency budget. This configuration is fixed for the runtime's lifetime; dynamic log-level configuration is Step 1.9. It is not a Spring application.yml binding yet.

## Policy strategies

| Policy | When capacity is available | When queue is full |
|---|---|---|
| DROP_NEW | Admit | Drop the incoming event immediately, including ERROR |
| BLOCK_WITH_TIMEOUT | Admit | Wait for capacity up to maxWait; drop if the wait expires |
| WAIT_FOR_WARN_ERROR | Admit | TRACE/DEBUG/INFO drop immediately; WARN/ERROR wait up to maxWait |

WAIT_FOR_WARN_ERROR is severity-aware admission, not a priority queue. It does not evict earlier INFO events, reorder admitted events or guarantee an ERROR event is written. A WARN or ERROR event may still time out or fail after admission.

No policy performs synchronous producer I/O. A synchronous fallback could block on the same slow sink, reorder events and complicate shutdown, so this implementation does not use it. DROP_OLDEST is another possible policy but can discard earlier important events already admitted; it is not implemented. Durable audit records must use a separate mechanism.

```mermaid
flowchart TD
    E[Enabled immutable event] --> C{Runtime accepting?}
    C -->|No| R[Count rejected-after-close]
    C -->|Yes| Q{Queue has capacity?}
    Q -->|Yes| A[Admit, update depth and peak]
    Q -->|No| F[Count full encounter]
    F --> P{Policy permits wait?}
    P -->|No| D[Count dropped-full]
    P -->|Yes| W[Wait on spaceAvailable condition]
    W --> S{Stopped, interrupted or timeout?}
    S -->|Stopped| R
    S -->|Interrupted| I[Count interruption, restore interrupt status]
    S -->|Timed out| T[Count timeout and dropped-full]
    S -->|No| N{Space now available?}
    N -->|Yes| A
    N -->|No| W
    A --> B[Signal consumer]
```

## Implementation: BlockingQueue, admission lock and Conditions

The bounded ArrayBlockingQueue from Step 1.6 remains. The dispatcher now uses a fair ReentrantLock with two Conditions:

- workAvailable: consumer waits when the queue is empty and runtime still accepts work.
- spaceAvailable: eligible producers wait when the queue is full.

The admission lock coordinates both queue modifications and lifecycle, so the metric snapshot is consistent and enqueue cannot race past stop. It is an extra coordination layer around the queue's built-in synchronization. All queue accesses happen while the admission lock is held. There is no formatting, file I/O, sleep or thread join under the lock.

A waiting producer calls awaitNanos on the condition. The operation releases the lock while waiting, then reacquires it before returning. This lets the consumer take an event and lets close signal waiting producers. The loop rechecks stop, the remaining duration and available capacity to handle spurious wakeups and competing producers. Timeout is a bounded condition wait, not a hard wall-clock latency guarantee: lock contention, scheduling and event construction can add overhead.

The consumer waits on workAvailable when empty instead of the previous periodic 100 ms poll. It polls one event under the gate and signals waiting producers when a slot opens. It releases the gate before calling CompositeAppender. Signal-all is simple and guards against a timed-out or interrupted waiter leaving capacity unused; it can wake multiple competing threads, so evaluate contention in performance testing. The lock is fair, but waiting producer admission is not guaranteed to be strictly first-come-first-served. Once events are admitted, a single worker still processes them in FIFO queue order.

```mermaid
sequenceDiagram
    participant P as Application producer
    participant G as ReentrantLock + queue
    participant W as Logging worker
    participant S as Appender
    P->>G: lock, offer(event)
    alt Capacity available
        G-->>P: admitted, unlock, return
    else Queue full and wait allowed
        P->>G: awaitNanos releases gate
        W->>G: lock, dequeue, signal spaceAvailable
        W->>S: unlock, format and write
        G-->>P: reacquire gate, recheck
        P->>G: offer if open and time remains
        G-->>P: admitted or rejected/timeout, unlock
    end
```

On producer interruption while waiting, the dispatcher counts the interruption, restores the thread interrupt flag and returns. It does not perform a retry or throw an ordinary application-blocking exception. That event was not admitted. On close, the dispatcher stops admission under the same lock, wakes both conditions, drains queued entries and closes the destinations. Waiting producers reject rather than enqueue after closure. A stalled destination can still delay close indefinitely; bounded shutdown is covered in Step 1.10.

## Queue metrics

Call runtime.getAsyncQueueMetrics() for one immutable snapshot (all queue and dispatcher counters are copied under the admission lock). A synchronous runtime reports zeros for async-only metrics. Do not call the snapshot per message unless necessary; it briefly acquires the gate. External Micrometer/Actuator publishing comes in Phase 2.

| Metric | Meaning |
|---|---|
| queueCapacity | Configured pending-event slots |
| queueDepth | Pending events, excluding the in-flight event |
| remainingCapacity() | Capacity minus depth |
| utilization() | Depth divided by capacity, 0.0–1.0 |
| highWaterMark | Maximum pending depth reached since startup |
| waitingProducers | Number currently waiting/rechecking capacity |
| enqueuedCount | Successfully admitted events (not confirmed writes) |
| fullQueueEncounterCount | Enabled calls that initially encountered a full queue, counted once per call |
| droppedFullCount | All capacity-related losses, immediate drops plus timed-out waits |
| timedOutCount | Subset of droppedFullCount caused by timed-out waits; don't double-count it |
| interruptedCount | Events not admitted because backpressure wait was interrupted |
| rejectedAfterCloseCount | Events rejected when the runtime stops accepting, including woken waiters |
| dispatchFailureCount | Admitted events whose fan-out ultimately threw an ordinary RuntimeException |
| abandonedCount | Pending entries cleared on fatal worker exit |

Existing runtime getters for enqueue, drops, dispatch failures and rejection remain compatible. The runtime's appenderFailureCount counts failed destination attempts, which is distinct from dispatchFailureCount (one event can fail at multiple destinations). None of these counters turn diagnostic logging into exactly-once or durable delivery.

Useful alerts later: queue utilization repeatedly near capacity, increasing drop/timeout rate, growing waiting producer count, destination failures, and abandoned events. Measure rates/ranges over time rather than overreact to one full snapshot.

## Demo: compare all three policies

Git Bash:

```bash
./gradlew clean build
./gradlew :logging-core:overflowDemo
```

Windows PowerShell:

```powershell
.\gradlew.bat clean build
.\gradlew.bat :logging-core:overflowDemo
```

The task runs OverflowDemo.main. It intentionally configures one queue slot and uses a latch to hold a fake destination busy. One event is in flight, a second fills the queue, and an extra event invokes the overflow policy. This guarantees saturation regardless of machine speed. The fake sink only records messages in memory; it is not a benchmark.

Expected final outcomes:

| Policy | Admitted | Dropped | Timed out |
|---|---:|---:|---:|
| DROP_NEW | 2 | 1 | 0 |
| BLOCK_WITH_TIMEOUT | 2 | 1 | 1 |
| WAIT_FOR_WARN_ERROR | 3 | 1 | 0 |

The severity-aware case drops an extra INFO, observes a WARN producer waiting, then releases the consumer so the WARN can be admitted. The demo prints utilization-related metrics before release and final metrics after drain. Existing demo and asyncDemo are unchanged.

## Testing

10 new JUnit tests (79 total defined):

1. Default async configuration and synchronous zero metrics.
2. Invalid capacity, policy and duration validation.
3. Exact pending depth, capacity, utilization, peak and DROP_NEW accounting.
4. Waiting producer admission when capacity opens.
5. Timeout while consumer remains blocked.
6. Low-severity drops and WARN/ERROR wait then admission.
7. ERROR timeout under severity-aware policy.
8. Interrupted producer accounting and preserved interrupt status.
9. Close wakes waiting producers and rejects new admissions.
10. Four waiting producers recover without loss or queue capacity violations.

The tests use latches to force saturation rather than relying on incidental scheduling. Test timeouts guard against hangs; they are not latency benchmarks. Run CI and inspect test reports for verified results.

## Interview Q&A

**What is backpressure?** Slowing or limiting producers when the consumer cannot keep up. Here a timed wait explicitly transfers some pressure to the application thread instead of expanding memory forever.

**Is a bounded queue sufficient to avoid OutOfMemoryError?** No. Event count is capped, but event size, thread concurrency, pending waiting producers and other allocations still matter.

**What is the difference between offer, put, poll and take?** Non-timed offer fails immediately when full; put waits for space. Non-timed poll returns null when empty; take waits for an element. Timed variants support bounded waiting. Here we use non-timed offer/poll inside an external gate and Conditions to coordinate stop, policies and metrics atomically.

**Why use while rather than if around a Condition?** Wakeups can be spurious, and other producers may consume the newly available slot first. Recheck the predicate and remaining time after every wakeup.

**Why not hold the producer lock until there is space?** The consumer needs to acquire that gate to remove events, so holding it while waiting could deadlock. Condition.awaitNanos releases the gate; joining and appender I/O also occur outside it.

**Could WARN/ERROR still be lost?** Yes. They may time out, be interrupted, be rejected during shutdown or fail at the sink. Severity-aware waiting is a trade-off, not a reliable audit protocol.

**What is the difference between high-water mark and queue depth?** Depth is current pending count; high-water mark is the highest count observed since startup.

**Should every microservice use the same capacity and overflow policy?** Standardize the defaults but tune per-service based on request latency budgets, event sizes, producer/sink rates and operational requirements.

## Next

Step 1.8 — sensitive data masking, context allowlisting, bounded event and exception snapshots, and full exception logging. The remainder of the original roadmap, including file rotation, dynamic configuration, graceful shutdown and Artifactory publishing, remains unchanged.
