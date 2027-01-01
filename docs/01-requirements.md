# 01 — Functional and non-functional requirements

## Scope

One reusable Java library embedded as a JAR inside each service process, not a separate logging microservice. Phase 1 implements the engine without external logging frameworks. Phase 2 demonstrates integration with established frameworks and centralized collection.

### Functional requirements

| ID | Requirement | Acceptance criterion | Planned step |
|---|---|---|---|
| FR-01 | Levels and threshold filtering | TRACE, DEBUG, INFO, WARN, ERROR; disabled events are not emitted | 1.2 |
| FR-02 | Structured log events | Timestamp (UTC), service, logger, level, thread, message, context, exception details | 1.2–1.3 |
| FR-03 | Destinations and formats | Console/file and plain text/valid JSON; extensible appender interface | 1.3–1.4 |
| FR-04 | Contextual logging | Custom MDC with correlation/trace/request IDs; isolated per thread, snapshot before handoff | 1.5 |
| FR-05 | Asynchronous logging | Producer-consumer pipeline; event creation and I/O on separate threads | 1.6 |
| FR-06 | Overflow policy | Configurable bounded queue and explicit drop/block/fallback behavior; observable drops | 1.7 |
| FR-07 | Security and exceptions | Redact sensitive fields and known secret patterns prior to queueing/output, including exceptions; no secrets in internal diagnostics | 1.8 |
| FR-08 | Runtime configuration | Configurable threshold and sinks; controlled dynamic level changes | 1.9 |
| FR-09 | Rotation | File rotation by size/time with bounded retention | 1.9 |
| FR-10 | Lifecycle | Isolate sink failures; drain on orderly shutdown up to a timeout; report remaining loss | 1.10 |
| FR-11 | Runtime metrics | Queue occupancy, accepted/dropped events and sink failures | 1.7–1.11, 2.6 |
| FR-12 | Packaging | Versioned API/core JARs with Maven metadata; independent consumer resolves core and transitive API without Spring; optional Maven-format Artifactory publication; production-style starter in Phase 2 | 1.12, 2.2–2.4 |
| FR-13 | Central collection | Consistent JSON to stdout and external log collector to centralized sink | 2.7–2.8 |
| FR-14 | Distributed correlation | Propagate validated correlation/trace context across service boundaries | 2.5 |

### Non-functional requirements

| ID | Quality | Design / validation |
|---|---|---|
| NFR-01 | Thread safety | Concurrent producers, immutable event snapshots, safe publication and concurrent stress tests |
| NFR-02 | Low latency | Filter early; keep normal logging I/O off the producer thread; benchmark producer latency and throughput |
| NFR-03 | Bounded memory | Limit queue capacity and event size; saturation tests; no unbounded retries |
| NFR-04 | Reliability | Document loss semantics, count drops/failures, isolate faulty appenders and gracefully drain |
| NFR-05 | Availability | Ordinary sink failures should not take down business processing |
| NFR-06 | Security/privacy | Avoid logging secrets by design; allowlist context; redact as defense-in-depth; least access and secure transport at collector |
| NFR-07 | Scalability | Independent queues per service instance; centralized collector handles fan-in |
| NFR-08 | Extensibility | SOLID, stable public API, plug-in appender and formatter interfaces |
| NFR-09 | Compatibility | Java 17 baseline; Phase 1 runtime has no external logging dependencies |
| NFR-10 | Observability | Expose loss, lag, queue health and failure counters and alert thresholds |
| NFR-11 | Testability | Deterministic unit tests, concurrency tests, failure injection and repeatable load tests |
| NFR-12 | Maintainability | Semantic versioning, documentation, CI and backwards-compatible API changes |

## Proposed performance targets and measurement

Illustrative interview design targets, subject to workload and hardware benchmarking with the Step 1.11 harness: support at least 5,000 events/second per instance for small messages and a fast sink; keep normal asynchronous producer p95 logging-call latency (including capture, masking and admission) below 1 ms. Start with 10,000 queue slots; adjust using measured event size, throughput, and memory budget. A count-bounded queue alone does not bound memory if individual messages/context/exception details are unbounded. The Phase 1.11 benchmark records attempted and fully delivered events per second, p50/p95/p99 producer-call latency, drain duration and loss/queue metrics. CI uses a small smoke workload and archives the CSV; these targets are acceptance hypotheses, not a pass/fail threshold or production SLA. Validate on representative hardware, sink and workload.

## Explicit trade-offs

Diagnostic logs are not guaranteed durable or exactly-once. Drops, process crashes, collector outages and abrupt shutdown can cause loss. Audit/compliance/security records that require durable retention need a separate durable audit pipeline. Never use arbitrary log messages as a reliable business transaction ledger.

Log masking is defense-in-depth, not permission to log secrets. Prefer allowlisted fields, omit request bodies/headers by default, and keep sensitive data out of exception messages. Do not log credentials, raw bearer tokens, SSNs or insurance customer records.
