# Enterprise Logging Library

An interview-oriented Java logging library for multiple microservices. Phase 1 builds the logging engine using Core Java alone; Phase 2 adds a separate production-style Spring Boot integration using established logging frameworks.

## Current milestone

Phase 1.2 — immutable log events and an initial synchronous logger with level filtering.

- Java 17 and Gradle multi-project build
- `logging-api`: public `Logger`, `LogLevel`, immutable `LogEvent` and `ExceptionDetails`
- `logging-core`: `SynchronousLogger`, depending only on `logging-api` and the JDK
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

Run the demonstration: `./gradlew :logging-core:demo` (or `.\\gradlew.bat :logging-core:demo` in Windows PowerShell). DEBUG is filtered; INFO, WARN and ERROR are emitted to the example callback.

API tests only: `./gradlew :logging-api:test` (or `.\gradlew.bat :logging-api:test` on Windows).
The reports are under each module’s `build/reports/tests/test/index.html`.

Inspect the API's runtime dependency graph:

```bash
./gradlew :logging-api:dependencies --configuration runtimeClasspath
./gradlew :logging-core:dependencies --configuration runtimeClasspath
```

## Learning guide

Start with [Requirements](docs/01-requirements.md), then [Architecture](docs/02-architecture.md), [Roadmap](docs/03-roadmap.md), [Step 1.1 walkthrough](docs/04-phase-1.1-foundation.md), and [Step 1.2 walkthrough and interview questions](docs/05-phase-1.2-log-event.md).

Each later step will extend the source code and knowledge base. No production logging or audit-delivery guarantees are claimed at this milestone.
