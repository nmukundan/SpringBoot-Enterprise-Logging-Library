# 14 — Step 1.11: Concurrency, performance and overload testing

## Goal

Validate that the Core Java logging runtime behaves correctly under contention, then measure its performance without confusing fast dropped calls with successful delivery. This phase does not add a runtime dependency or change the library API.

## 1. Deterministic correctness and stress tests

```mermaid
flowchart LR
    P1[Producer 1] --> L[Shared Logger]
    P2[Producer 2] --> L
    P8[Producer 8] --> L
    L --> C[Capture producer MDC and mask]
    C --> Q[Bounded queue]
    Q --> W[Single consumer]
    W --> A[Recording or gated test appender]
    Q --> M[Coherent queue accounting]
    A --> V[Verify unique events, order and context]
```

| Test | Workload | Assertions |
|---|---|---|
| Concurrent lossless | 8 producers × 500 entries, queue large enough | 4,000 unique events; per-producer ordering; immutable MDC; masked password; all accepted and delivered |
| Deterministic overload | 8 producers × 200 entries while worker is gated; 64-slot DROP_NEW queue | 64 queued + 1 in flight; exactly 1,536 drops; peak never exceeds capacity; accepted events delivered once |
| Waiting policy contention | 8 producers × 200 entries, four-slot BLOCK_WITH_TIMEOUT queue | Attempts equal accepted plus drops; timed-out drops counted once; no duplicate delivered event; peak bounded; waiters return |
| Shutdown race | 8 producers × 250 calls while a 32-slot queue is gated and shutdown races admission | Every call is admitted, dropped or rejected once; abandoned queued records counted exactly once; only in-flight event may complete |
| Benchmark smoke | Four benchmark modes with a small workload | Valid percentile calculation, argument bounds, successful accounting and report structure; no arbitrary speed assertion |

Important: FIFO guarantees order of queue admissions, not a global timestamp sort. Independent producers can race. Ordered delivery within one producer follows sequential log-call admission. Latches establish the saturation state rather than relying on arbitrary sleeps; test wait timeouts protect against deadlocked tests, not service-level latency goals.

The admission identity after a coherent metrics snapshot:

```text
enqueued = successful_dispatch + dispatch_failure + abandoned
           + queue_depth + in_flight
```

Pre-admission outcomes are separate. A timed-out queue wait is already included in droppedFullCount; do not add it twice.

## 2. Repeatable comparative benchmark

PerformanceDemo is a test-source Java main class, invoked by Gradle JavaExec, not part of either published JAR. It measures four modes with multiple concurrent producer threads, one shared Logger, synthetic safe IDs and a constant small INFO message (DEBUG in the filtered scenario).

| Scenario | Destination and configuration | Why |
|---|---|---|
| FILTERED | DEBUG disabled at INFO, sync runtime | Baseline early filtering; no event allocation expected |
| SYNC_FAST | JSON formatter plus counting sink on producer | Includes formatting and sync fan-out |
| ASYNC_FAST | Same fast sink, 10,000-slot BLOCK_WITH_TIMEOUT queue, 100ms maximum wait for full queue | Compare producer call latency and actual delivery; waiting timeouts can drop records |
| ASYNC_OVERLOAD | JSON formatter plus approximately 0.5ms synthetic per-event delay, 64-slot DROP_NEW queue | Observe queue saturation, drops and apparent low producer latency during overload |

The counting sink actually formats each enabled event; it accumulates formatted character counts but does not print or write to disk. The synthetic delay uses LockSupport.parkNanos, so the real delay is subject to scheduler behavior and is not exact. The harness does not simulate disk fsync, real network collectors, exception-heavy traffic or open-loop arrival rates.

### Run locally

From the root:

```bash
./gradlew clean build
./gradlew :logging-core:performanceDemo
```

By default, each scenario warms up with up to 1,000 calls per producer, then runs three measured rounds with four producers × 5,000 calls. A fresh runtime is created for each round (warmup results are not reported). Customize:

```bash
./gradlew :logging-core:performanceDemo --args="8 10000 3"
```

Arguments are producers, calls per producer, measured rounds. Limits: 1–32 producers, positive calls, at most 200,000 attempts per round, 1–8 rounds. Latency sample arrays are preallocated, not retained as log events. Report files (overwritten on the next run):

- logging-core/build/reports/performance/results.csv
- logging-core/build/reports/performance/environment.txt

GitHub Actions runs the smoke workload with 2 producers × 1,000 calls, one measured round, after the full test suite. The CSV and environment report are uploaded as logging-performance-smoke (seven-day retention). Timing is informational; a broken accounting invariant fails the build. Download the artifact from the workflow run, or reproduce locally.

## 3. How to interpret the results

```mermaid
sequenceDiagram
    participant P as Producer threads
    participant L as Logger
    participant Q as Queue
    participant W as Worker
    participant S as Sink
    P->>P: Start monotonic timer
    P->>L: log
    L->>Q: Capture and attempt admission
    L-->>P: Return (accepted or dropped)
    P->>P: Save producer elapsed nanoseconds
    Q->>W: Dequeue accepted event
    W->>S: Format and deliver
    P->>W: After all calls, wait for shutdown/drain
    W-->>P: Completed delivery accounting
```

| Metric | Meaning |
|---|---|
| attempts_per_sec | All call attempts / elapsed producer wall time, including disabled or dropped calls |
| delivered_per_sec | Successful destination deliveries / total producer plus drain wall time (includes shutdown) |
| p50_us / p95_us / p99_us | Nearest-rank percentiles of full logger call duration in microseconds |
| producer_ms / drain_ms | Wall time for producer workload and subsequent drain/resource close |
| filtered / accepted / delivered | Disabled calls, accepted enabled calls and successful writes |
| dropped_full / timed_out_drops | Full-queue drops; timed-out drops are a subset |
| dispatch_failures | Failed async dispatch attempts (a benchmark run with failures does not pass accounting) |
| queue_peak | Maximum pending queue depth; sync reports zero |
| formatted_chars | Counting sink's formatted character count, not UTF-8 bytes or memory usage |

The p95 producer call latency is **not end-to-end event latency**. It includes capture, redaction, MDC snapshot and admission (plus destination formatting/I/O in sync mode), but excludes the async wait in the queue and later consumer delivery. End-to-end events per second and drain time help expose backlog. A high attempt rate during DROP_NEW can hide severe loss; always compare accepted and delivered counts.

The original illustrative target is 5,000 delivered small events/second with a fast sink and p95 async producer-call latency below 1,000 microseconds (1 ms), at a representative workload and hardware with acceptable loss. Do not claim it based on filtered or dropped calls. Compare the ASYNC_FAST rows, check zero or an explicitly accepted loss budget, and repeat several runs. CI smoke measurements are not representative hardware guarantees. This harness is a finite closed-loop burst, so it cannot measure sustained offered-load behavior or coordinated-omission-corrected service latency.

For a real deployment, repeat with actual appenders, event distributions, producer counts, heap limits, GC settings and container CPU limits; use a profiler/JFR or a rigorous JMH benchmark for deeper microbenchmarking. A bounded queue plus bounded retained event fields limits queued payload, but is not a JVM memory guarantee. No heap/GC budget, production load SLA, or real collector bottleneck is certified by this harness.

## Recorded CI smoke baseline

Historical measurement from [GitHub Actions run 52883126145](https://github.com/nmukundan/SpringBoot-Enterprise-Logging-Library/actions/runs/52883126145) (2 producers × 1,000 calls, one measured round following warmup; OpenJDK 17.0.21.1, Linux amd64, four reported processors, max heap approximately 4.19 GB).

| Scenario | Attempted | Delivered | Full drops | Attempt rate/s | Delivered rate/s | p95 call (µs) | Queue peak |
|---|---:|---:|---:|---:|---:|---:|---:|
| FILTERED | 2,000 | 0 | 0 | 4,599,266.0 | 0.0 | 0.321 | 0 |
| SYNC_FAST | 2,000 | 2,000 | 0 | 16,778.5 | 16,727.3 | 230.122 | 0 |
| ASYNC_FAST | 2,000 | 2,000 | 0 | 86,524.9 | 84,062.8 | 27.662 | 353 |
| ASYNC_OVERLOAD | 2,000 | 96 | 1,904 | 95,438.2 | 1,641.2 | 25.228 | 64 |

All four scenarios had zero dispatch failures. The fast asynchronous case met the illustrative small-message/fast-sink targets in this short controlled run; the overload case dropped 95.2% of attempts despite fast caller latency. The run confirms the reporting mechanism and demonstrates the trade-off, not a production SLA, statistically rigorous comparison, or sustained capacity claim. Different machines and runs can give substantially different results. The original CSV/environment report was uploaded with seven-day retention; the historical table above remains in this document.

## 4. Interview Q&A

**How do you prove thread safety?** Check unique identities, MDC isolation, per-producer order, immutable events and conservation under multiple producers; deterministic stress tests supplement code inspection and do not prove all possible schedules.

**Does asynchronous logging always outperform synchronous logging?** No. Async adds queue coordination and a single consumer. It decouples caller I/O latency, but throughput is limited by the slowest destination and drops or blocking may occur under saturation.

**What is p95?** At least 95% of measured call samples finish at or below the reported value using nearest-rank. Tail latency can differ greatly from the average.

**What is the difference between throughput and successful delivery rate?** Attempt throughput includes disabled, dropped and successful calls. Delivery rate counts actually successful dispatches per elapsed workload plus drain time. A fast drop is not a successful log.

**What should you monitor in production?** Queue utilization/peak, admission loss, dispatch failures, in-flight work, shutdown abandonment, destination errors, service CPU and memory. Benchmark per instance, then scale/collect independently.

## Next

Step 1.12 — version and publish API/core JARs to a Maven-format repository (Artifactory compatible) and demonstrate use by a separate consuming application. Credentials must remain external.
