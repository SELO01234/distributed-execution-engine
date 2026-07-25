package org.setu.core.service;

import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.ExecutionRequest;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.ResourceProfile;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.exception.InsufficientCapacityException;
import org.setu.core.ports.in.RunExecutionUseCase;
import org.setu.core.ports.out.ProjectAnalysisPort;
import org.setu.core.ports.out.ReportingPort;
import org.setu.core.ports.out.TestDiscoveryPort;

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

    public ExecutionOrchestrator(
            ProjectAnalysisPort projectAnalysisPort,
            TestDiscoveryPort testDiscoveryPort,
            SchedulingEngine schedulingEngine,
            WorkerManager workerManager,
            ResultAggregator resultAggregator,
            ReportingPort reportingPort
    ) {
        this.projectAnalysisPort = Objects.requireNonNull(projectAnalysisPort, "projectAnalysisPort must not be null");
        this.testDiscoveryPort = Objects.requireNonNull(testDiscoveryPort, "testDiscoveryPort must not be null");
        this.schedulingEngine = Objects.requireNonNull(schedulingEngine, "schedulingEngine must not be null");
        this.workerManager = Objects.requireNonNull(workerManager, "workerManager must not be null");
        this.resultAggregator = Objects.requireNonNull(resultAggregator, "resultAggregator must not be null");
        this.reportingPort = Objects.requireNonNull(reportingPort, "reportingPort must not be null");
    }

    @Override
    public ExecutionSummary run(ExecutionRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        // Cheapest pre-flight check, and the one that depends least on the
        // project itself, so it runs before anything else — including
        // project analysis — to fail as fast as possible.
        verifyCapacity(request);

        Instant startedAt = Instant.now();

        ProjectMetadata projectMetadata = projectAnalysisPort.analyze(request.projectPath());
        List<TestUnit> testUnits = testDiscoveryPort.discoverTests(projectMetadata);

        if (testUnits.isEmpty()) {
            // Not an error: a project can legitimately have no tests. There is
            // nothing to schedule or run, so short-circuit rather than pass an
            // empty list into SchedulingEngine, which rejects it as a guard
            // against silently producing zero batches for a non-empty run.
            return finish(List.of(), startedAt, request.projectPath());
        }

        List<ExecutionBatch> batches = schedulingEngine.createBatches(testUnits, request.maxParallelWorkers());
        List<WorkerResult> workerResults = workerManager.runBatches(
                batches, request.projectPath(), request.failFast(), reportingPort::onWorkerEvent);

        return finish(workerResults, startedAt, request.projectPath());
    }

    private ExecutionSummary finish(List<WorkerResult> workerResults, Instant startedAt, Path projectPath) {
        ExecutionSummary summary = resultAggregator.aggregate(workerResults, startedAt, Instant.now(), projectPath);
        reportingPort.onExecutionSummary(summary);
        return summary;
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
