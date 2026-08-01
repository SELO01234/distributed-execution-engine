# Build Runner

Distributed test execution engine for accelerating software builds.

## What it is

Build Runner speeds up test suites by discovering a project's tests, splitting them into batches, and running each batch in parallel inside its own isolated Docker container — the way a CI matrix parallelizes stages, but applied to a single project's test suite, on a single machine.

It is intentionally **CI-platform agnostic**: it's a plain command-line tool that any build pipeline can invoke, not a CI service of its own.

```bash
build-runner --runner=maven --path=/workspace/project --max-workers=4
```

Given a project, it:

1. Detects the build tool and validates the project structure (currently Maven).
2. Discovers test classes.
3. Splits them across up to `--max-workers` batches — evenly by count by default, or by each class's real historical duration when a [history store](#history-based-scheduling-history-config) is configured.
4. Runs each batch in its own Docker container, streaming live, color-coded, per-worker logs as it goes.
5. Reads each container's real Surefire test reports — not just its exit code — to recover an accurate, per-test pass/fail/skip breakdown, so one failing class doesn't get mistaken for every class in its batch having failed.
6. Instruments each worker with JaCoCo and merges every worker's raw coverage data into a single `target/site/jacoco/jacoco.xml` — the same report a plain sequential `mvn test` run would produce, despite the tests having run split across N containers.
7. Aggregates every worker's results into a single summary and exit code.

## Usage

### Prerequisites

- Java 21+
- Docker Desktop (or another reachable Docker daemon), running. Build Runner builds its own worker image automatically the first time it's needed — there's no manual `docker build` step.

### Build

```bash
mvn package
```

Produces a single, standalone executable jar at `target/build-runner-1.0.0-SNAPSHOT.jar` with every dependency bundled in.

### Run

```bash
java -jar target/build-runner-1.0.0-SNAPSHOT.jar --runner=maven --path=/path/to/your/project --max-workers=4
```

### Options

| Option | Required | Default | Description |
|---|---|---|---|
| `--path=<path>` | yes | — | Root directory of the project to run against; must exist and be a directory. |
| `--runner=<runner>` | yes | — | Build tool to run tests with. Currently supported: `maven`. |
| `--max-workers=<n>` | no | `4` | Maximum number of workers to run in parallel. |
| `--fail-fast` | no | `false` | Terminate remaining workers as soon as one fails, instead of letting all finish. |
| `--config=<path>` | no | — | Worker catalog YAML file (see below). Falls back to the `BUILD_RUNNER_CONFIG` environment variable if omitted; if neither is given, the runner's bundled default worker image is used. |
| `-h`, `--help` | no | | Show help and exit. |
| `-V`, `--version` | no | | Print version information and exit. |

### Worker catalog config (`--config`)

By default, Build Runner runs tests inside an image it builds and manages itself. If your organization runs its own container registry, needs a specific JDK vendor/version, or wants to tune per-worker CPU/memory, point `--config` (or the `BUILD_RUNNER_CONFIG` environment variable) at a **worker catalog** — a YAML file describing which image and resources to use per `--runner` type:

```yaml
runners:
  - type: maven
    language: java
    runtimes:
      - version: "21"
        image: myharbor.example.com/java/jdk21-worker:1.0
        cpu_cores: 2
        memory: 512Mi
        default: true
      - version: "17"
        image: myharbor.example.com/java/jdk17-worker:1.0
        cpu_cores: 1
        memory: 256Mi

  - type: go            # reserved for a future runner; harmless to list today
    language: go
    runtimes:
      - version: "1.22"
        image: myharbor.example.com/go/go1.22-worker:1.0
        default: true
```

```bash
build-runner --path=/workspace/project --runner=maven --config=/etc/build-runner/catalog.yml

# or, so the same command line works unchanged across every project/language an agent drives:
export BUILD_RUNNER_CONFIG=/etc/build-runner/catalog.yml
build-runner --path=/workspace/project --runner=maven
```

**How it's resolved:**
- One catalog can describe multiple runner types at once — `--runner` selects which `runners[]` entry applies. A catalog entry for a runner type this build has no adapter for yet (e.g. `go` today) is simply ignored, not an error.
- Within the selected entry, the runtime marked `default: true` is used (or the sole entry, if there's only one — no need to mark it). A catalog file the CLI can't find, or a runner type/runtime it can't resolve unambiguously, fails fast with a configuration error before anything runs.
- `cpu_cores`/`memory` are each optional, independently of one another; whichever is omitted falls back to the same default this tool otherwise uses. `memory` accepts `Ki`/`Mi`/`Gi`/`Ti` binary quantities or a plain byte count.
- The image is pulled from its registry using the Docker daemon's own credentials (i.e. whatever `docker login` you've already done on the host) — the catalog file never holds a registry credential itself, and is meant to live outside the project repo rather than be committed to it.

**The image must speak Build Runner's worker contract**, not just be a JDK image: its entrypoint receives one argument per test unit (`org.example.FooTest` or `org.example.FooTest#method`), is expected to run them via Maven against the project mounted at its working directory, and must exit with Maven's own exit code. It's also expected to attach JaCoCo's agent (via the `org.jacoco:jacoco-maven-plugin:<version>:prepare-agent` ad-hoc goal — never declared in the *target* project's own `pom.xml`) ahead of `test`, so build-runner can merge coverage across workers (see [Coverage](#coverage) below); an image whose entrypoint skips this step will still run tests correctly, but no `jacoco.xml` will ever be produced for that run — silently, not as an error. `src/main/resources/docker/worker/maven/Dockerfile` and `run-tests.sh` are exactly that — build from them (swapping in your own base image or registry) rather than pointing `image:` at a bare `eclipse-temurin`/`openjdk` tag, which has no idea what to do with a test class name.

### History-based scheduling (`history:` config)

By default, Build Runner splits tests evenly by count — it has no notion of how long any given class actually takes. Point it at a shared **PostgreSQL** database via the same worker catalog YAML file used above, and it switches to balancing batches by each class's *real*, historical execution duration instead:

```yaml
history:
  host: db.internal.example.com
  port: 5432                       # optional, defaults to 5432
  database: build_runner_history
  username: build_runner
  password_env: BUILD_RUNNER_DB_PASSWORD   # optional; this is already the default
```

The password itself is never written to the YAML file — `password_env` names an environment variable to read it from at connection time:

```bash
export BUILD_RUNNER_DB_PASSWORD=your-password
build-runner --path=/workspace/project --runner=maven --config=/etc/build-runner/catalog.yml
```

**How it works:**
- Every run records each test class's duration and outcome to the database — a bounded rolling window of the last 10 runs per class, not an unbounded log; older runs are pruned automatically as new ones come in.
- The next run reads those durations back and bin-packs classes into batches longest-processing-time-first, so a handful of slow classes get spread across different workers instead of landing together by chance.
- A brand-new project with no history yet, or a class with no recorded runs, falls back to a neutral flat duration for that class — everything still runs, batching just isn't yet duration-aware for it. Expect the first couple of runs against a fresh project to be noisier than later ones, as the rolling window fills in.
- **If `history:` is omitted entirely**, nothing changes: no database connection is attempted, and batching stays even-by-count.
- **If `history:` is present but the database is unreachable** (bad host/port/credentials), the whole invocation fails immediately with a clear configuration error, before any test runs — never a silent fallback to even distribution.

The schema (two small tables, `project` and `test_class_execution`) is created automatically on first connection — no manual migration step.

### Exit codes

| Code | Meaning |
|---|---|
| `0` | Every test passed on every worker. |
| `1` | Execution completed, but at least one test failed or a worker crashed. |
| `2` | Configuration error — invalid CLI arguments, or a pre-flight failure (e.g. the project isn't a Maven project). |
| `3` | Internal error — an unexpected exception, not a normal build outcome. |

### Example output

```
[15:41:23.485] [worker-2] Started batch batch-2
[15:41:23.535] [worker-1] Started batch batch-1
[15:41:41.282] [worker-2] Running BetaTest
[15:41:41.375] [worker-1] Running AlphaTest
[15:41:41.878] [worker-2] 7 passed, 0 failed, 0 skipped in 19s
[15:41:53.662] [worker-1] 5 passed, 0 failed, 0 skipped in 30s

Aggregating reports...
Coverage report written to /workspace/project/target/site/jacoco/jacoco.xml
12 passed, 0 failed, 0 skipped (12 total)
Finished in 30s.
BUILD SUCCESSFUL
```

Each worker's lines are rendered in a consistent color for the duration of the run, so output from workers running concurrently stays easy to follow. Set the `NO_COLOR` environment variable to disable this.

## Coverage

Build Runner produces a single, real `jacoco.xml` even though tests run split across N isolated containers — not a partial view from whichever worker happened to run a given class.

Each worker attaches JaCoCo's Java agent (via the `prepare-agent` ad-hoc goal, never declared in your project's own `pom.xml`) ahead of `test`, so it writes raw execution data (`target/jacoco.exec`) rather than a report. Before that worker's isolated `target/` is torn down, Build Runner stages that raw data out; once every worker has finished, it merges all of it — using JaCoCo's own library directly, the same way `jacoco:merge` + `jacoco:report` do internally — into one report at:

```
<project>/target/site/jacoco/jacoco.xml
```

the exact path a plain sequential `mvn test` + JaCoCo run would produce, so existing tooling that already looks there (CI coverage gates, IDE plugins, SonarQube, etc.) picks it up unchanged. The console prints the report's path once it's written (see "Example output" above); if that line is missing, no coverage data was produced that run — e.g. every worker crashed before running a test, or (for a `--config`-supplied image) that image's entrypoint doesn't attach the JaCoCo agent (see the worker catalog note above).

Coverage collection is always on — there's no flag to disable it.

## Architecture

Build Runner follows **Hexagonal Architecture (Ports & Adapters)**.

```
                       INPUT ADAPTERS
                CLI (picocli) · future: REST
                            |
                       input port
                            v
                      CORE HEXAGON
          SchedulingEngine · WorkerManager · ResultAggregator
                            |
                      output ports
                            v
                      OUTPUT ADAPTERS
  Docker (workers) · Maven (discovery) · Console (reporting) · JaCoCo (coverage merge)
```

The **core** (`org.setu.core`) holds the domain model and orchestration logic — scheduling, worker lifecycle management, result aggregation — and has zero dependency on Docker, Maven, JaCoCo, or the CLI. It only knows about the **ports** it depends on: interfaces like `WorkerPort`, `ProjectAnalysisPort`, `TestDiscoveryPort`, `ReportingPort`, and `CoverageMergePort`. Every concrete technology lives in an **adapter** (`org.setu.adapter`) that implements one of those ports.

### Why this architecture

- **The core logic has to outlive any one technology choice.** Docker, Maven, and the console renderer are all implementation details; none of them should leak into how tests get scheduled or how results get merged. Swapping Docker for a different execution backend, or adding a Gradle discovery adapter, means writing a new adapter against an existing port — the scheduling and aggregation logic in the core doesn't change at all.
- **It matches the project's own goal of being CI-platform agnostic.** Because the core has no framework or platform dependency, the same scheduling/aggregation logic works whether it's driven from a shell, a future REST adapter, or embedded elsewhere.
- **It keeps the hardest logic independently testable.** `SchedulingEngine`, `WorkerManager`, and `ResultAggregator` are tested entirely against fake or mocked ports — no Docker daemon or real Maven project needed to verify batching, fail-fast behavior, or aggregation correctness. Every output adapter (`DockerWorkerAdapter`, `MavenTestDiscoveryAdapter`, and so on) is likewise tested in isolation against a mocked client rather than the real infrastructure it drives.
- **Each adapter has a single, narrow responsibility.** The CLI only parses arguments and translates outcomes into exit codes — it contains no scheduling logic. `DockerWorkerAdapter` only knows how to run a batch in a container — it has no idea how batches were formed. Keeping each piece this small is what makes the system safe to keep extending: more runners, more scheduling strategies, more output adapters, without having to redesign the core to fit them in.

## Project status

Early development. Currently supports Maven + JUnit projects, executed in Docker containers on a single machine, with even (count-based) or [historical-duration-aware](#history-based-scheduling-history-config) batch distribution and merged JaCoCo coverage reporting. See `CLAUDE.md` for the full architecture reference and roadmap — Spring-context grouping, flaky test detection, and additional execution backends are tracked there as future extensions, not yet implemented.
