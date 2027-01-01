# 03 — Agreed roadmap

## Phase 1 — Core Java implementation

- [x] 1.1 — Gradle foundation, requirements, architecture and initial API contracts (merged; build confirmed by user).
- [x] 1.2 — Immutable LogEvent, level filtering and first concrete logger (merged; build confirmed by user).
- [x] 1.3 — Console/file appenders, plain-text/JSON formatters (merged; build confirmed by user).
- [x] 1.4 — Factory, Strategy, Facade, Composite and managed shared runtime patterns (merged; build confirmed by user).
- [x] 1.5 — Custom MDC using ThreadLocal; context cleanup and propagation (merged; build and demo confirmed by user).
- [x] 1.6 — Asynchronous producer-consumer logging (merged; GitHub Actions passed).
- [x] 1.7 — Bounded queue, backpressure, overflow policies and counters (merged; GitHub Actions passed).
- [x] 1.8 — Secure data masking, MDC allowlist, bounded event fields and exception logging (merged; GitHub Actions passed).
- [x] 1.9 — Size/time file rotation with bounded archive retention and runtime log-level updates (merged; build and tests confirmed by user).
- [x] 1.10 — Failure isolation, per-destination metrics and bounded graceful shutdown (merged; build and shutdown demo confirmed by user).
- [x] 1.11 — Thread safety, concurrency, performance and overload testing (merged; build and tests confirmed by user).
- [x] 1.12 — Publish versioned API/core JARs using Gradle maven-publish, inspect packaged artifacts and demonstrate consumption from a separate build (implemented in this change; CI verification required). Artifactory publishing and resolution are opt-in with external configuration; actual remote deployment requires an accessible repository and credentials and has not been performed.

## Phase 2 — Production-style Spring Boot integration

- [ ] 2.1 — SLF4J and Logback integration.
- [ ] 2.2 — Custom Spring Boot Starter.
- [ ] 2.3 — Spring Boot auto-configuration.
- [ ] 2.4 — Integrate Policy Service and Claims Service.
- [ ] 2.5 — Correlation IDs, distributed tracing and OpenTelemetry.
- [ ] 2.6 — Micrometer and Actuator metrics.
- [ ] 2.7 — Centralized logging with Splunk or Elasticsearch.
- [ ] 2.8 — Docker and Kubernetes.
- [ ] 2.9 — Integration, performance and failure tests.

## Phase 3 — Knowledge base and interview preparation

Maintain requirements, diagrams, API design, examples, trade-offs and interview Q&A in docs at every milestone. At completion, consolidate the full architecture, design patterns, concurrency behavior, testing evidence, production considerations, and troubleshooting guide. No essential topic from the agreed plan will be skipped.
