# Enterprise Logging Library

An interview-oriented Java logging library for multiple microservices. Phase 1 builds the logging engine using Core Java alone; Phase 2 adds a separate production-style Spring Boot integration using established logging frameworks.

## Current milestone

Phase 1.6 — opt-in asynchronous producer-consumer logging, with producer-side immutable event and MDC capture.

- Java 17 and Gradle multi-project build
- `logging-api`: public `Logger`, `LogLevel`, immutable `LogEvent` and `ExceptionDetails`, `Appender` and `LogFormatter` contracts, and `CustomMDC`
- `logging-core`: `LoggingConfiguration`, `LoggingRuntime`, `LoggerFactory`, `SynchronousLogger`, `AsyncLogger`, shared `LogDispatcher`, `CompositeAppender`, console/file appenders and plain-text/JSON formatters; only the API and JDK are required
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

Run the new asynchronous demo: `./gradlew :logging-core:asyncDemo` (or `.\gradlew.bat :logging-core:asyncDemo` in Windows PowerShell). It shows the original producer thread name versus the background logging dispatcher thread, with the same captured request IDs. JSON output is appended to `logging-core/build/demo-logs/policy-service-async.jsonl`. The existing `demo` task remains synchronous.

The default runtime constructor is synchronous. Opt in via `LoggingRuntime.asynchronous(configuration, appenders)`. The async runtime has a 10,000-event bounded queue and a fixed drop-new policy in this milestone; configurable overflow/backpressure follows in Step 1.7. Always close the runtime to drain accepted records.

API tests only: `./gradlew :logging-api:test` (or `.\gradlew.bat :logging-api:test` on Windows).
The reports are under each module’s `build/reports/tests/test/index.html`.

Inspect the API's runtime dependency graph:

```bash
./gradlew :logging-api:dependencies --configuration runtimeClasspath
./gradlew :logging-core:dependencies --configuration runtimeClasspath
```

## Learning guide

Start with [Requirements](docs/01-requirements.md), then [Architecture](docs/02-architecture.md), [Roadmap](docs/03-roadmap.md), [Step 1.1 walkthrough](docs/04-phase-1.1-foundation.md), [Step 1.2 walkthrough](docs/05-phase-1.2-log-event.md), [Step 1.3 walkthrough](docs/06-phase-1.3-appenders-formatters.md), [Step 1.4 walkthrough](docs/07-phase-1.4-factory-shared-runtime.md), [Step 1.5 walkthrough](docs/08-phase-1.5-custom-mdc.md), and [Step 1.6 walkthrough and interview questions](docs/09-phase-1.6-async-logging.md).

Each later step will extend the source code and knowledge base. No production logging or audit-delivery guarantees are claimed at this milestone.
