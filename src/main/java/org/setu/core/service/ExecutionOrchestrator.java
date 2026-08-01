package org.setu.core.service;

import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.ExecutionRequest;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.ResourceProfile;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.exception.InsufficientCapacityException;
import org.setu.core.ports.in.RunExecutionUseCase;
import org.setu.core.ports.out.ProjectAnalysisPort;
import org.setu.core.ports.out.ReportingPort;
import org.setu.core.ports.out.TestDiscoveryPort;
import org.setu.core.ports.out.TestHistoryPort;
import org.setu.core.service.history.ClassLevelTestResultAggregator;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Implements {@link RunExecutionUseCase} by orchestrating the full pipeline:
 * project analysis, test discovery, scheduling, worker execution, and result
 * aggregation — forwarding live progress and the final outcome to a
 * {@link ReportingPort} throughout.
 *
 * <p>This is the one place in the core that is allowed to know about every
 * other core service and output port; every service it depends on only
 * knows about its own narrow slice (e.g. {@link WorkerManager} never sees a
 * {@link ReportingPort}, {@link ResultAggregator} never sees a
 * {@link org.setu.core.ports.out.WorkerPort}). This keeps the single
 * responsibility and dependency-inversion boundaries elsewhere in the core
 * intact while still giving the use case a single place to compose them.
 */
public final class ExecutionOrchestrator implements RunExecutionUseCase {

    /**
     * The percentage of detected total capacity that is never allocated to
     * workers, held back as fallback headroom for the host machine and the
     * execution technology itself (e.g. the Docker daemon).
     *
     * <p>Kept as an integer so the feasibility decision in
     * {@link #verifyCapacity(ExecutionRequest)} can be computed entirely with
     * integer arithmetic — see {@link #CAPACITY_RESERVE_FRACTION} for why that
     * matters.
     */
    private static final int CAPACITY_RESERVE_PERCENT = 10;

    /**
     * {@link #CAPACITY_RESERVE_PERCENT} expressed as a fraction, used only for
     * presentation (formatting the error message below). The accept/reject
     * decision itself must never use this: {@code total * CAPACITY_RESERVE_FRACTION}
     * is a {@code double} computation, and when the true usable-capacity/
     * per-worker-cost ratio lands exactly on an integer, binary floating-point
     * rounding can push the product a hair below that integer — silently
     * truncating one whole worker too many if fed into {@code Math.floor}.
     */
    private static final double CAPACITY_RESERVE_FRACTION = CAPACITY_RESERVE_PERCENT / 100.0;

    private final ProjectAnalysisPort projectAnalysisPort;
    private final TestDiscoveryPort testDiscoveryPort;
    private final SchedulingEngine schedulingEngine;
    private final WorkerManager workerManager;
    private final ResultAggregator resultAggregator;
    private final ReportingPort reportingPort;
    private final TestHistoryPort testHistoryPort;

    /**
     * @param testHistoryPort the store this orchestrator reads historical
     *                        test durations from (to derive the {@code
     *                        projectKey} handed to {@link SchedulingEngine})
     *                        and writes each run's results back to (see
     *                        {@link #finish}). When no history store is
     *                        configured, the composition root is expected to
     *                        inject {@code
     *                        core.service.history.NoOpTestHistoryPort} rather
     *                        than leave this {@code null}
     */
    public ExecutionOrchestrator(
            ProjectAnalysisPort projectAnalysisPort,
            TestDiscoveryPort testDiscoveryPort,
            SchedulingEngine schedulingEngine,
            WorkerManager workerManager,
            ResultAggregator resultAggregator,
            ReportingPort reportingPort,
            TestHistoryPort testHistoryPort
    ) {
        this.projectAnalysisPort = Objects.requireNonNull(projectAnalysisPort, "projectAnalysisPort must not be null");
        this.testDiscoveryPort = Objects.requireNonNull(testDiscoveryPort, "testDiscoveryPort must not be null");
        this.schedulingEngine = Objects.requireNonNull(schedulingEngine, "schedulingEngine must not be null");
        this.workerManager = Objects.requireNonNull(workerManager, "workerManager must not be null");
        this.resultAggregator = Objects.requireNonNull(resultAggregator, "resultAggregator must not be null");
        this.reportingPort = Objects.requireNonNull(reportingPort, "reportingPort must not be null");
        this.testHistoryPort = Objects.requireNonNull(testHistoryPort, "testHistoryPort must not be null");
    }

    /**
     * @param request the validated invocation configuration to run
     * @return the final aggregated outcome of the run
     */
    @Override
    public ExecutionSummary run(ExecutionRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        // Cheapest pre-flight check, and the one that depends least on the
        // project itself, so it runs before anything else — including
        // project analysis — to fail as fast as possible.
        verifyCapacity(request);

        Instant startedAt = Instant.now();

        ProjectMetadata projectMetadata = projectAnalysisPort.analyze(request.projectPath());
        // Derived once, right after project analysis, so both the scheduling
        // lookup and the post-run recording (in finish()) agree on exactly
        // the same project scope for this invocation.
        String projectKey = projectKeyOf(projectMetadata);
        List<TestUnit> testUnits = testDiscoveryPort.discoverTests(projectMetadata);

        if (testUnits.isEmpty()) {
            // Not an error: a project can legitimately have no tests. There is
            // nothing to schedule or run, so short-circuit rather than pass an
            // empty list into SchedulingEngine, which rejects it as a guard
            // against silently producing zero batches for a non-empty run.
            return finish(List.of(), startedAt, request.projectPath(), projectKey);
        }

        List<ExecutionBatch> batches = schedulingEngine.createBatches(testUnits, request.maxParallelWorkers(), projectKey);
        List<WorkerResult> workerResults = workerManager.runBatches(
                batches, request.projectPath(), request.failFast(), reportingPort::onWorkerEvent);

        return finish(workerResults, startedAt, request.projectPath(), projectKey);
    }

    /**
     * Aggregates {@code workerResults} into the final {@link ExecutionSummary},
     * reports it, and — unconditionally, even for an empty {@code
     * workerResults} — records every collected {@link TestResult} to {@link
     * #testHistoryPort} so future invocations' scheduling decisions can
     * benefit from this run's timings. Recording happens before the summary
     * is built so a failure specific to result aggregation or reporting can
     * never suppress an otherwise-successful write to history; {@link
     * TestHistoryPort} implementations are expected to treat an empty list
     * as a harmless no-op.
     *
     * <p>The flattened {@code TestResult}s collected here may be reported at
     * method granularity — {@code
     * org.setu.adapter.out.docker.WorkerBatchResultAssembler} deliberately
     * emits one result per test method (keyed like {@code
     * "org.example.ATest#methodName"}) whenever a real Surefire report is
     * available, for granular per-test console detail. History, however,
     * must be recorded at class granularity: {@code
     * core.service.scheduling.HistoricalDurationStrategy} looks up average
     * durations keyed by the class-level {@link
     * org.setu.core.domain.TestUnitId}s that {@link TestUnit}s (and
     * therefore batches) are built from, and a method-level key can never
     * match a class-level lookup. {@link ClassLevelTestResultAggregator}
     * bridges this gap by collapsing method-level results back down to one
     * result per class — summing durations and rolling up outcomes — right
     * before they are handed to {@link #testHistoryPort}, so what gets
     * recorded is always in the same vocabulary the scheduler will later
     * query it in.
     *
     * @param workerResults every worker's outcome for this run; possibly
     *                      empty (a project with no discovered tests)
     * @param startedAt     when this run began, for the summary's duration
     * @param projectPath   the project root, for the summary
     * @param projectKey    this run's project scope, as derived by {@link
     *                      #projectKeyOf}, used to record results under the
     *                      same scope {@link #run} looked history up under
     * @return the final aggregated outcome
     */
    private ExecutionSummary finish(
            List<WorkerResult> workerResults, Instant startedAt, Path projectPath, String projectKey) {
        List<TestResult> allTestResults = workerResults.stream()
                .flatMap(workerResult -> workerResult.testResults().stream())
                .toList();
        testHistoryPort.recordResults(projectKey, ClassLevelTestResultAggregator.aggregate(allTestResults));

        ExecutionSummary summary = resultAggregator.aggregate(workerResults, startedAt, Instant.now(), projectPath);
        reportingPort.onExecutionSummary(summary);
        return summary;
    }

    /**
     * Derives the opaque project scope used to key both historical-duration
     * lookups (via {@link SchedulingEngine}) and result recording (in {@link
     * #finish}), from metadata already collected during project analysis —
     * no separate analysis step is needed just for this.
     *
     * <p>Prefers {@code groupId:artifactId} from {@link
     * ProjectMetadata#attributes()} (e.g. as collected from a Maven POM),
     * since that identifies a project stably regardless of which directory
     * or machine it happens to be checked out into — important for a central,
     * shared history store queried across many different CI agents. Falls
     * back to the project's absolute, normalized path when either attribute
     * is unavailable (e.g. an unrecognized build tool), which is at least
     * stable across repeated runs on the same machine even if not across
     * machines.
     *
     * @param metadata the project metadata collected by {@link
     *                 #projectAnalysisPort}
     * @return the opaque project key to scope this run's {@link
     * TestHistoryPort} interactions to
     */
    private static String projectKeyOf(ProjectMetadata metadata) {
        String groupId = metadata.attributes().get("groupId");
        String artifactId = metadata.attributes().get("artifactId");
        if (groupId != null && artifactId != null) {
            return groupId + ":" + artifactId;
        }
        return metadata.projectPath().toAbsolutePath().normalize().toString();
    }

    /**
     * Verifies that {@code request.maxParallelWorkers()} does not exceed how
     * many workers the execution technology can actually support, given its
     * currently reported total capacity, a per-worker resource cost, and a
     * {@link #CAPACITY_RESERVE_FRACTION} safety reserve that is never handed
     * out to workers.
     *
     * @throws InsufficientCapacityException if the request exceeds the
     *                                        computed maximum feasible worker
     *                                        count
     */
    private void verifyCapacity(ExecutionRequest request) {
        ResourceProfile totalCapacity = workerManager.describeAvailableCapacity();
        ResourceProfile perWorkerCost = workerManager.describePerWorkerCost();

        // The actual accept/reject decision is done entirely in integer (long)
        // arithmetic — no `double` anywhere — so it has no rounding-direction
        // dependency. `cpuCores` and `memoryBytes` are already integer-valued,
        // so applying the reserve as "keep (100 - reserve%) / 100" and letting
        // integer division floor (it already does, for non-negative operands)
        // gives an exact result instead of one that can drift a hair below a
        // true integer boundary the way `total * 0.9` can in floating point.
        // The `long` cast on cpuCores runs first so the multiplication can't
        // overflow `int` before promotion; `memoryBytes` is already a `long`.
        long usableCpuCores = (long) totalCapacity.cpuCores() * (100 - CAPACITY_RESERVE_PERCENT) / 100;
        long usableMemoryBytes = totalCapacity.memoryBytes() * (100 - CAPACITY_RESERVE_PERCENT) / 100;

        int maxFeasibleWorkers = (int) Math.min(
                usableCpuCores / perWorkerCost.cpuCores(),
                usableMemoryBytes / perWorkerCost.memoryBytes());

        if (request.maxParallelWorkers() <= maxFeasibleWorkers) {
            return;
        }

        // Everything from here on is presentation only (the error message),
        // so floating-point formatting is fine — it can no longer affect the
        // decision above.
        double displayUsableCpuCores = totalCapacity.cpuCores() * (1 - CAPACITY_RESERVE_FRACTION);
        double displayUsableMemoryBytes = totalCapacity.memoryBytes() * (1 - CAPACITY_RESERVE_FRACTION);
        double reservedCpuCores = totalCapacity.cpuCores() * CAPACITY_RESERVE_FRACTION;
        double reservedMemoryBytes = totalCapacity.memoryBytes() * CAPACITY_RESERVE_FRACTION;

        // ExecutionRequest enforces maxParallelWorkers >= 1 everywhere, so "reduce
        // to 0" is not an instruction the user could ever follow — special-case it.
        String recommendation = maxFeasibleWorkers == 0
                ? "This host currently cannot run any workers within the reserved safety margin; "
                        + "increase the resources available to the execution technology."
                : "Reduce --max-workers to " + maxFeasibleWorkers
                        + " or fewer, or increase the resources available to the execution technology.";

        String message = String.format(
                """
                Requested --max-workers=%d exceeds what this machine/execution technology can currently support.

                Detected total capacity: %d CPU core(s), %.0f MB memory
                Reserved safety margin (%.0f%%, never allocated to workers): %.2f CPU core(s), %.0f MB memory
                Usable capacity after reserve: %.2f CPU core(s), %.0f MB memory
                Estimated container specs (per worker): %d CPU core(s), %.0f MB memory
                Maximum feasible workers at this capacity: %d

                %s
                """,
                request.maxParallelWorkers(),
                totalCapacity.cpuCores(), bytesToMb(totalCapacity.memoryBytes()),
                CAPACITY_RESERVE_FRACTION * 100, reservedCpuCores, bytesToMb(reservedMemoryBytes),
                displayUsableCpuCores, bytesToMb(displayUsableMemoryBytes),
                perWorkerCost.cpuCores(), bytesToMb(perWorkerCost.memoryBytes()),
                maxFeasibleWorkers,
                recommendation);

        throw new InsufficientCapacityException(message);
    }

    private static double bytesToMb(double bytes) {
        return bytes / (1024.0 * 1024.0);
    }
}
