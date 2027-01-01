# Enterprise Logging Library

An interview-oriented Java logging library for multiple microservices. Phase 1 builds the logging engine using Core Java alone; Phase 2 adds a separate production-style Spring Boot integration using established logging frameworks.

## Current milestone

Phase 1.12 — versioned Maven artifacts and verification from an independent Java application; optional JFrog Artifactory publication.

- Java 17 and Gradle multi-project build
- `logging-api`: public `Logger`, `LogLevel`, immutable `LogEvent` and `ExceptionDetails`, `Appender` and `LogFormatter` contracts, and `CustomMDC`
- `logging-core`: `LoggingConfiguration`, `LoggingRuntime`, `LoggerFactory`, `SynchronousLogger`, `AsyncLogger`, shared `LogDispatcher`, `AsyncLoggingConfiguration`, `OverflowPolicy`, `AsyncQueueMetrics`, `LogSecurityConfiguration`, `CompositeAppender`, console, file and rolling-file appenders and plain-text/JSON formatters; only the API and JDK are required
- JUnit 5 for tests only; no SLF4J, Log4j, or Logback in Phase 1

## Build and test

Install JDK 17 and open the repository root in IntelliJ as a Gradle project.

Windows PowerShell:

```powershell
.\gradlew.bat clean build
```

Git Bash / Linux / macOS:

```bash
./gradlew clean build
```

Run the demonstration: `./gradlew :logging-core:demo` (or `.\gradlew.bat :logging-core:demo` in Windows PowerShell). Two named loggers share one runtime. Three request logs (including one executor-worker log) carry the same synthetic request and correlation IDs; the following task on that reused worker has empty context. DEBUG is filtered. All four enabled events reach the console as plain text and `logging-core/build/demo-logs/policy-service.jsonl` as newline-delimited JSON. The file is appended to on each demo run.

Run the asynchronous demo: `./gradlew :logging-core:asyncDemo` (or `.\gradlew.bat :logging-core:asyncDemo` in Windows PowerShell). It shows the original producer thread name versus the background logging dispatcher thread, with the same captured request IDs. JSON output is appended to `logging-core/build/demo-logs/policy-service-async.jsonl`. The existing `demo` task remains synchronous.

The default runtime constructor is synchronous. Opt in via `LoggingRuntime.asynchronous(configuration, appenders)`. The default async runtime retains a 10,000-event bounded queue and DROP_NEW. To configure, pass a third argument: `new AsyncLoggingConfiguration(1000, OverflowPolicy.WAIT_FOR_WARN_ERROR, Duration.ofMillis(50))`. Always close the runtime to drain accepted records; close waits up to five seconds. For a custom deadline and outcome, call `runtime.shutdown(Duration.ofSeconds(2))`.

Run `./gradlew :logging-core:overflowDemo` (or `.\gradlew.bat :logging-core:overflowDemo` in PowerShell) to saturate a one-slot queue deterministically and compare DROP_NEW, BLOCK_WITH_TIMEOUT and WAIT_FOR_WARN_ERROR. Inspect `runtime.getAsyncQueueMetrics()` for depth, utilization, high-water mark, waiting producers and admission outcomes.

Run `./gradlew :logging-core:securityDemo` (or `.\gradlew.bat :logging-core:securityDemo` in PowerShell). The demo uses synthetic credentials, including exception causes and suppressed exceptions. Both loggers now sanitize fields before handing off an immutable event; only allowlisted MDC keys are emitted. Oversize fields are replaced, not partially copied. Defaults keep requestId, correlationId, traceId and spanId; customize via the third argument to LoggingConfiguration. This is defense-in-depth: never log raw credentials, headers or customer records.

Run `./gradlew :logging-core:rollingDemo` (or `.\gradlew.bat :logging-core:rollingDemo` in PowerShell). It uses an opt-in RollingFileAppender with a 1024-byte file limit and two retained archives, prints the new demonstration directory under `logging-core/build/demo-logs`, and shows live level changes on existing loggers. Runtime-wide default: `runtime.setThreshold(LogLevel.DEBUG)`; exact-name override: `runtime.setLoggerThreshold("PolicyValidator", LogLevel.WARN)`; remove it with `runtime.clearLoggerThreshold("PolicyValidator")`. The original FileAppender is still available. Each rolling target and its reserved archive names require one exclusive appender/process owner.

Run `./gradlew :logging-core:shutdownDemo` (or `.\gradlew.bat :logging-core:shutdownDemo` in PowerShell). It demonstrates ordinary destination failure isolation, safe per-destination counters (`runtime.getAppenderMetrics()`), and bounded shutdown of a stalled asynchronous destination. On timeout pending queue entries are discarded and counted; an in-flight write may finish later. The runtime never forcibly kills threads or closes a destination concurrently with an accepted write. Check the returned ShutdownResult before deciding whether shutdown succeeded. Synchronous application threads can still block in a slow sink; use async mode to isolate application latency.

Run `./gradlew :logging-core:performanceDemo` (or `.\gradlew.bat :logging-core:performanceDemo` in PowerShell) to compare disabled filtering, synchronous fast JSON formatting, asynchronous fast delivery and asynchronous overload. Defaults: four producers, 5000 calls each, three measured rounds after warmup. Customize with `--args="8 10000 3"` (producers, calls per producer, rounds). The CSV and environment report are written to `logging-core/build/reports/performance/`. CI runs a smaller workload and uploads the report; timings are informational, accounting failures fail the build. No production latency SLA is asserted.

API tests only: `./gradlew :logging-api:test` (or `.\gradlew.bat :logging-api:test` on Windows).
The reports are under each module’s `build/reports/tests/test/index.html`.

Inspect the API's runtime dependency graph:

```bash
./gradlew :logging-api:dependencies --configuration runtimeClasspath
./gradlew :logging-core:dependencies --configuration runtimeClasspath
```

## Publish and consume the library

Publish both modules into an isolated Maven repository and inspect the generated JARs and POMs:

```bash
./gradlew -PlibraryVersion=0.1.0 verifyPublishedArtifacts
./gradlew -p examples/published-consumer -PlibraryVersion=0.1.0 --refresh-dependencies clean run
```

The consumer is a separate Gradle build with no project dependency. Its only library dependency is `com.enterprise.logging:logging-core:0.1.0`, which brings in the same version of `logging-api` transitively. Omit the version property in both commands to use the default `0.1.0-SNAPSHOT`. The repository lives under `build/maven-repository`; a root clean removes it. Use `./gradlew publishToMavenLocal` to publish to the local Maven cache instead, and `-PuseMavenLocal=true` on the consumer.

See [Step 1.12](docs/15-phase-1.12-publishing-consumption.md) for the optional Artifactory configuration, distribution flow and interview questions. No remote upload happens by default.

## Learning guide

Start with [Requirements](docs/01-requirements.md), then [Architecture](docs/02-architecture.md), [Roadmap](docs/03-roadmap.md), [Step 1.1 walkthrough](docs/04-phase-1.1-foundation.md), [Step 1.2 walkthrough](docs/05-phase-1.2-log-event.md), [Step 1.3 walkthrough](docs/06-phase-1.3-appenders-formatters.md), [Step 1.4 walkthrough](docs/07-phase-1.4-factory-shared-runtime.md), [Step 1.5 walkthrough](docs/08-phase-1.5-custom-mdc.md), [Step 1.6 walkthrough](docs/09-phase-1.6-async-logging.md), [Step 1.7 walkthrough](docs/10-phase-1.7-backpressure-overflow.md), [Step 1.8 walkthrough](docs/11-phase-1.8-security-exceptions.md), [Step 1.9 walkthrough](docs/12-phase-1.9-rotation-dynamic-levels.md), [Step 1.10 walkthrough](docs/13-phase-1.10-failure-shutdown.md), [Step 1.11 walkthrough and interview questions](docs/14-phase-1.11-concurrency-performance.md), and [Step 1.12 walkthrough](docs/15-phase-1.12-publishing-consumption.md).

Each later step will extend the source code and knowledge base. No production logging or audit-delivery guarantees are claimed at this milestone.
