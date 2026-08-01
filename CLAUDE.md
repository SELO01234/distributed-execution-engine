# CLAUDE.md

This file provides guidance to Claude Code when working with code in this repository.
 
---

## Project Overview

**Build Runner** (`org.setu:build-runner`) is a distributed test execution engine designed to accelerate software builds by parallelizing test execution inside isolated worker containers. It is a Java 21 Maven project, currently in early development.

The project is intentionally **CI-platform agnostic**. It integrates with any build system capable of invoking a command-line application.

```bash
build-runner --runner=maven --path=/workspace/project
```

From the perspective of the caller, the tool behaves like any standard build command. Internally, it discovers tests, schedules them, executes them in parallel worker containers, aggregates results, and streams live logs.
 
---

## Commands

```bash
# Build (compile + package JAR)
mvn package
 
# Compile only
mvn compile
 
# Run all tests
mvn test
 
# Run a single test class
mvn test -Dtest=MyTestClass
 
# Run a single test method
mvn test -Dtest=MyTestClass#myTestMethod
 
# Run the application
java -jar target/build-runner-1.0.0-SNAPSHOT.jar
```
 
---

## Project Structure

This project follows **Hexagonal Architecture (Ports & Adapters)**. The core domain has zero dependencies on frameworks, Docker, or the CLI. All external concerns attach through port interfaces.

```
src/main/java/org/setu/
├── core/                        # Pure domain — no framework dependencies
│   ├── domain/                  # Immutable models: TestUnit, ExecutionBatch, WorkerResult, ExecutionSummary
│   ├── ports/
│   │   ├── in/                  # Input ports (use-case interfaces the CLI calls)
│   │   └── out/                 # Output ports (interfaces core depends on): WorkerPort, TestDiscoveryPort, ProjectAnalysisPort, ReportingPort, CoverageMergePort, TestHistoryPort
│   └── service/                 # Core implementations: SchedulingEngine, ResultAggregator, WorkerManager
│       ├── scheduling/          # SchedulingStrategy implementations: EvenDistributionStrategy, HistoricalDurationStrategy
│       └── history/             # NoOpTestHistoryPort (round-robin fallback default), ClassLevelTestResultAggregator
│
└── adapter/
    ├── in/
    │   └── cli/                 # BuildRunnerCommand (picocli) — translates CLI args → core calls
    └── out/
        ├── docker/              # DockerWorkerAdapter implements WorkerPort
        ├── maven/               # MavenTestDiscoveryAdapter implements TestDiscoveryPort
        ├── console/             # ConsoleRenderingAdapter implements ReportingPort
        ├── coverage/            # JacocoCoverageMergeAdapter implements CoverageMergePort
        ├── config/              # WorkerCatalog / HistoryDatabaseConfig YAML parsing
        └── history/             # PostgresTestHistoryAdapter implements TestHistoryPort
```

- **Entry point:** `org.setu.Main` (configured as the JAR manifest main class)
- **Test root mirrors source root:** `src/test/java/org/setu/`

---

## Key Dependencies

| Dependency | Purpose |
|---|---|
| [picocli](https://picocli.info/) (`info.picocli:picocli`) | CLI argument parsing. Annotation processor wired into Maven compiler plugin. |
| `com.github.docker-java:docker-java` (httpclient5 transport) | Docker integration for managing execution containers. |
| `org.postgresql:postgresql` | JDBC driver for the optional Postgres-backed history store (`PostgresTestHistoryAdapter`), used by historical-duration-aware scheduling. |
| SLF4J API + Logback Classic | Logging. |
| Lombok | Compile-time annotation processor. Not bundled in the final JAR. |
| JUnit Jupiter + Mockito | Testing. |
 
---

## Project Goals

- Reduce total build execution time.
- Execute tests inside isolated containers.
- Preserve compatibility with existing build pipelines.
- Produce a single aggregated result.
- Stream live worker logs.
- Be extensible for future build systems and execution platforms.
---

## Non Goals

The following are intentionally out of scope for the current phase:

- CI/CD platform implementation.
- Dynamic build agent provisioning.
- Kubernetes scheduling.
- Distributed build queues.
- Remote execution across multiple machines.
- Incremental build caching.
  These may become future extensions but must not influence the current architecture.

---

## High-Level Architecture

The architecture is **Hexagonal (Ports & Adapters)**. The core hexagon is technology-agnostic; adapters plug in from the outside.

```
┌─────────────────────────────────────────────────────┐
│                   INPUT ADAPTERS                    │
│            CLI (picocli) · future: REST             │
└───────────────────────┬─────────────────────────────┘
                        │ calls input port
             ┌──────────▼──────────────┐
             │      CORE HEXAGON       │
             │  ┌───────────────────┐  │
             │  │  SchedulingEngine │  │
             │  │  ResultAggregator │  │
             │  │  WorkerManager    │  │
             │  └───────────────────┘  │
             │   depends on out-ports  │
             └──────────┬──────────────┘
                        │ calls output ports
┌───────────────────────▼─────────────────────────────┐
│                  OUTPUT ADAPTERS                    │
│  DockerWorker · MavenDiscovery · ConsoleRenderer    │
│  · JacocoCoverageMerge · PostgresTestHistory        │
└─────────────────────────────────────────────────────┘
```

**Layer mapping:**

| Component | Layer |
|---|---|
| CLI (`BuildRunnerCommand`) | Input adapter |
| `RunExecutionUseCase` | Input port |
| `SchedulingEngine`, `ResultAggregator`, `WorkerManager` | Core service |
| `WorkerPort`, `TestDiscoveryPort`, `ProjectAnalysisPort`, `ReportingPort`, `CoverageMergePort`, `TestHistoryPort` | Output ports |
| `DockerWorkerAdapter`, `MavenTestDiscoveryAdapter`, `ConsoleRenderingAdapter`, `JacocoCoverageMergeAdapter`, `PostgresTestHistoryAdapter` | Output adapters |

Each component has a single responsibility and communicates through interfaces.
 
---

## Core Components

### CLI
- Parse user arguments.
- Validate configuration.
- Start execution.
- Return final exit code.
- Must contain **no scheduling logic**.
### Project Analyzer
- Detect project type and build tool.
- Validate project structure.
- Collect execution metadata.
- Must **never execute tests**.
### Test Discovery
- Discover executable tests.
- Produce a normalized list of test units.
- Remain independent from scheduling.
- Initially targets **Maven + JUnit**. Future support should be extensible.
### Scheduling Engine
The heart of the system.
- Analyze discovered tests and divide them into execution batches.
- Decide worker allocation and balance workload.
- Must **not know how workers are executed**.
- Scheduling algorithms are pluggable via `SchedulingStrategy`. Implemented today:
    - **Even distribution** (`EvenDistributionStrategy`) — round-robin by count. The default, and the automatic fallback whenever no history store is configured.
    - **Historical duration balancing** (`HistoricalDurationStrategy`) — bin-packs classes by real historical duration (longest-processing-time-first), read from a `TestHistoryPort`. Backed by `PostgresTestHistoryAdapter` when the worker catalog config declares a `history:` block; see the README's "History-based scheduling" section for setup and the exact fallback/fail-fast rules.
  Not yet implemented, tracked in the roadmap below:
    - Spring context-aware scheduling
    - Resource-aware scheduling
### Worker Manager
- Create, monitor, and destroy workers.
- Handle worker failures.
- Owns the worker lifecycle.
- Must contain **no scheduling logic**.
### Worker
- Executes an assigned batch of tests.
- Exposes a protocol rather than simply running shell commands.
- Emits structured events:
    - `Started`, `Progress`, `LogOutput`, `TestCompleted`, `Failure`, `CoverageGenerated`, `Finished`
- Must **never communicate directly with the console**.
### Result Aggregator
- Merge JUnit and coverage reports.
- Aggregate worker failures.
- Produce final execution summary.
- Must be **independent of console rendering**.
### Console Renderer
- Converts structured worker events into user-visible output.
- **Only the renderer owns console output.**
  Example output:
```
[worker-1] Initializing Spring context...
[worker-2] Running UserServiceTest...
[worker-1] 174 tests passed
[worker-3] PaymentServiceTest FAILED
 
Aggregating reports...
Coverage merged.
Finished in 6m 12s.
```
 
---

## Design Principles

**Single Responsibility** — Every module has exactly one responsibility.

**Composition over Inheritance** — Prefer composition.

**Interfaces before Implementations** — Major components communicate through interfaces. Implementations are replaceable without modifying higher-level components.

**Dependency Inversion** — Core scheduling logic must never depend on Docker or any specific execution technology. Execution is abstracted behind worker interfaces.

**Event-Driven Communication** — Components communicate using events (`WorkerStarted`, `WorkerLog`, `WorkerFailed`, `WorkerFinished`) rather than tightly coupled callbacks.

**Deterministic Execution** — Given identical inputs and scheduling strategy, execution should be reproducible.
 
---

## Logging Philosophy

Logs are first-class outputs. Every worker log must be:
- Timestamped.
- Associated with a worker identifier.
- Streamed in real time.
- Preserved after execution.
  The central renderer is responsible for all log formatting.

---

## Error Handling

Worker failures must **not** immediately terminate the entire execution unless explicitly configured to do so. The system should:
- Collect failures.
- Continue remaining workers when possible.
- Aggregate failures.
- Return a meaningful final summary.
---

## Coding Standards

- Keep modules small and cohesive.
- Avoid global state.
- Prefer immutable models.
- Favor explicitness over hidden behavior.
- Every public component must be documented.
- Unit tests are **required** for scheduling logic.
---

## Future Roadmap

Potential future features (enabled through extension, not architectural redesign):

- Spring context grouping.
- Flaky test detection (the history store's `test_class_execution` table already records per-run outcomes, but nothing consumes them for flakiness yet).
- Distributed execution and Kubernetes worker implementation.
- Remote worker pools.
- Build cache integration.
- Web dashboard and plugin ecosystem.