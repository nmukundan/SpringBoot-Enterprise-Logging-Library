# Enterprise Logging Library

An interview-oriented Java logging library for multiple microservices. Phase 1 builds the logging engine using Core Java alone; Phase 2 adds a separate production-style Spring Boot integration using established logging frameworks.

## Current milestone

Phase 1.1 — project foundation and public logging contracts. This milestone is intentionally not a working logging engine yet.

- Java 17 and Gradle multi-project build
- `logging-api`: public `Logger` interface and `LogLevel` enum
- `logging-core`: future implementation module, depending only on `logging-api`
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

API tests only: `./gradlew :logging-api:test` (or `.\gradlew.bat :logging-api:test` on Windows).
The test report is under `logging-api/build/reports/tests/test/index.html`.

Inspect the API's runtime dependency graph:

```bash
./gradlew :logging-api:dependencies --configuration runtimeClasspath
./gradlew :logging-core:dependencies --configuration runtimeClasspath
```

## Learning guide

Start with [Requirements](docs/01-requirements.md), then [Architecture](docs/02-architecture.md), [Roadmap](docs/03-roadmap.md), and [Step 1.1 walkthrough and interview questions](docs/04-phase-1.1-foundation.md).

Each later step will extend the source code and knowledge base. No production logging or audit-delivery guarantees are claimed at this milestone.
