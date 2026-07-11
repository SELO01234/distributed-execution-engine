package org.setu.core.service;

import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.ExecutionRequest;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.WorkerResult;
import org.setu.core.ports.in.RunExecutionUseCase;
import org.setu.core.ports.out.ProjectAnalysisPort;
import org.setu.core.ports.out.ReportingPort;
import org.setu.core.ports.out.TestDiscoveryPort;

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

        Instant startedAt = Instant.now();

        ProjectMetadata projectMetadata = projectAnalysisPort.analyze(request.projectPath());
        List<TestUnit> testUnits = testDiscoveryPort.discoverTests(projectMetadata);

        if (testUnits.isEmpty()) {
            // Not an error: a project can legitimately have no tests. There is
            // nothing to schedule or run, so short-circuit rather than pass an
            // empty list into SchedulingEngine, which rejects it as a guard
            // against silently producing zero batches for a non-empty run.
            return finish(List.of(), startedAt);
        }

        List<ExecutionBatch> batches = schedulingEngine.createBatches(testUnits, request.maxParallelWorkers());
        List<WorkerResult> workerResults = workerManager.runBatches(
                batches, request.projectPath(), request.failFast(), reportingPort::onWorkerEvent);

        return finish(workerResults, startedAt);
    }

    private ExecutionSummary finish(List<WorkerResult> workerResults, Instant startedAt) {
        ExecutionSummary summary = resultAggregator.aggregate(workerResults, startedAt, Instant.now());
        reportingPort.onExecutionSummary(summary);
        return summary;
    }
}
