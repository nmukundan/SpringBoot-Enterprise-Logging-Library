# 04 — Step 1.1: Foundation

## What have we built?

Two Gradle modules: a public API (`logging-api`) and the future implementation (`logging-core`). Consumers will ultimately receive a configured logger through a factory, but this step intentionally contains no concrete engine or output destination.

```java
// Example of future application-side use, once a concrete logger exists:
void createPolicy(Logger logger) {
    logger.info("Creating policy");
}
```

## How to understand the API

- `LogLevel` defines explicit increasing severities. An INFO threshold accepts INFO/WARN/ERROR and filters TRACE/DEBUG.
- `isEnabled(level)` lets callers avoid expensive string generation before a disabled logging call; concrete logger implementations must still enforce filtering.
- `log(level, message, throwable)` is the central contract. Convenience methods delegate to it. Default methods reduce duplication for each implementation.
- `Logger` is an interface to decouple business code from storage, formatting, filtering and asynchronous dispatch.
- The test double records calls only to demonstrate delegation; it is not a real logger or concurrency implementation.

## Why separate API and core?

Depend on stable abstractions (Dependency Inversion Principle), not the implementation. A mock or test double can replace a concrete engine without changing service code. The eventual public library is a normal JAR, not a web application. No Spring, databases or running external services are necessary for Step 1.1.

## Verify

Run `./gradlew clean build` in Git Bash or `.\gradlew.bat clean build` in Windows PowerShell. Four JUnit tests are currently defined: severity threshold pairs, invalid threshold, convenience method delegation, and exception preservation. Actual level filtering, event immutability and real I/O are later milestones.

## Interview questions

**Why not just write a separate logging microservice?** A synchronous network call for every log would couple application availability and latency to the logging service. Use a local library and asynchronous external aggregation.

**Do we need SLF4J or Log4j?** No. This phase uses Core Java to demonstrate how the internals work. For production, prefer proven frameworks, and build reusable conventions and integration on top of them.

**How will a logger be thread-safe?** The API specifies concurrent use. In subsequent steps, immutable snapshots, thread-safe queues, controlled shared lifecycle and safe configuration visibility will implement and prove that requirement.

**Why is a bounded queue important?** It caps pending event count, so a slow sink cannot indefinitely grow the queue. It does not alone cap total bytes; event-size limits and an explicit overflow policy are also required.

**What is MDC?** A contextual key-value store, typically backed by ThreadLocal. It associates a request ID with log events without passing it through every log invocation. It must be snapshotted on the producer before worker handoff and cleaned up when requests finish.

**Next:** Step 1.2 introduces an immutable LogEvent and a minimal concrete logger with active threshold filtering.
