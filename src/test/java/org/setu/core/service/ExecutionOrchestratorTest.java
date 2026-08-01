package org.setu.core.service;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.ExecutionRequest;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.ResourceProfile;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.domain.exception.InsufficientCapacityException;
import org.setu.core.ports.out.CoverageMergePort;
import org.setu.core.ports.out.ProjectAnalysisPort;
import org.setu.core.ports.out.ReportingPort;
import org.setu.core.ports.out.TestHistoryPort;
import org.setu.core.ports.out.WorkerPort;
import org.setu.core.service.history.NoOpTestHistoryPort;
import org.setu.core.service.scheduling.EvenDistributionStrategy;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExecutionOrchestratorTest {

    /**
     * None of these tests produce any coverage data, so {@link
     * ResultAggregator} never calls this port; it exists only to satisfy
     * {@link ResultAggregator}'s constructor.
     */
    private static final CoverageMergePort NO_OP_COVERAGE_MERGE_PORT =
            (rawReports, classesDirectory, projectRoot) -> Optional.empty();

    /**
     * Used by every test that isn't specifically exercising history
     * recording — a real no-op implementation rather than a mock, since most
     * of these tests have no assertions to make about it.
     */
    private static final TestHistoryPort NO_OP_TEST_HISTORY_PORT = new NoOpTestHistoryPort();

    @Test
    void shortCircuitsWithAnEmptySuccessfulSummaryWhenNoTestsAreDiscovered() {
        List<ExecutionBatch> submittedBatches = new ArrayList<>();
        WorkerPort workerPort = stubbedCapacityPort((batch, projectPath, listener) -> {
            submittedBatches.add(batch);
            throw new AssertionError("no batch should ever be submitted when there are no tests");
        });
        RecordingReportingPort reportingPort = new RecordingReportingPort();

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                reportingPort,
                NO_OP_TEST_HISTORY_PORT
        );

        ExecutionSummary summary = orchestrator.run(ExecutionRequest.of(Path.of("."), 4));

        assertTrue(summary.workerResults().isEmpty());
        assertTrue(summary.isSuccessful());
        assertTrue(submittedBatches.isEmpty());
        assertSame(summary, reportingPort.lastSummary);
    }

    @Test
    void schedulesRunsAndAggregatesDiscoveredTestsAcrossWorkers() {
        TestUnit unitA = TestUnit.ofClass(new TestUnitId("org.example.ATest"), "org.example.ATest");
        TestUnit unitB = TestUnit.ofClass(new TestUnitId("org.example.BTest"), "org.example.BTest");

        RecordingReportingPort reportingPort = new RecordingReportingPort();
        WorkerPort workerPort = stubbedCapacityPort((batch, projectPath, listener) -> {
            WorkerId workerId = new WorkerId("worker-" + batch.id().value());
            listener.onWorkerEvent(new WorkerEvent.Started(workerId, Instant.now(), batch.id()));
            List<TestResult> testResults = batch.testUnits().stream()
                    .map(unit -> TestResult.passed(unit.id(), Duration.ofMillis(1)))
                    .toList();
            WorkerResult result = WorkerResult.completed(workerId, batch.id(), testResults, List.of(), Duration.ofMillis(1));
            return handle(workerId, batch.id(), result);
        });

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(unitA, unitB),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                reportingPort,
                NO_OP_TEST_HISTORY_PORT
        );

        ExecutionSummary summary = orchestrator.run(ExecutionRequest.of(Path.of("."), 2));

        assertEquals(2, summary.totalTests());
        assertTrue(summary.isSuccessful());
        assertFalse(reportingPort.events.isEmpty());
        assertSame(summary, reportingPort.lastSummary);
    }

    @Test
    void rejectsARequestWhoseMaxParallelWorkersExceedsFeasibleCapacityBeforeAnalyzingTheProject() {
        // 8 CPU cores / 8192 MB total, 1 core / 1024 MB per worker: usable capacity
        // after the 10% reserve is 7.2 cores and 7372.8 MB, so at most 7 workers are
        // feasible (memory is the binding dimension: floor(7372.8 / 1024) = 7).
        WorkerPort workerPort = stubbedCapacityPort(
                new ResourceProfile(8, 8192L * 1024 * 1024),
                new ResourceProfile(1, 1024L * 1024 * 1024),
                (batch, projectPath, listener) -> {
                    throw new AssertionError("no batch should ever be submitted when capacity is insufficient");
                });
        ProjectAnalysisPort projectAnalysisPort = mock(ProjectAnalysisPort.class);
        when(projectAnalysisPort.analyze(any())).thenReturn(ProjectMetadata.of(Path.of("."), "maven"));
        RecordingReportingPort reportingPort = new RecordingReportingPort();

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                projectAnalysisPort,
                metadata -> List.of(),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                reportingPort,
                NO_OP_TEST_HISTORY_PORT
        );

        InsufficientCapacityException exception = assertThrows(InsufficientCapacityException.class,
                () -> orchestrator.run(ExecutionRequest.of(Path.of("."), 8)));

        assertTrue(exception.getMessage().contains("--max-workers=8"));
        assertTrue(exception.getMessage().contains("8 CPU core(s), 8192 MB memory"));
        assertTrue(exception.getMessage().contains("7"));
        verify(projectAnalysisPort, never()).analyze(any());
    }

    @Test
    void proceedsWhenRequestedWorkersExactlyEqualsMaxFeasibleWorkersBoundary() {
        // Same 8 CPU cores / 8192 MB total, 1 core / 1024 MB per worker capacity as
        // rejectsARequestWhoseMaxParallelWorkersExceedsFeasibleCapacityBeforeAnalyzingTheProject,
        // where maxFeasibleWorkers is 7 (memory-bound). Requesting exactly 7 — the
        // "<=" boundary — must be accepted, not rejected.
        TestUnit unit = TestUnit.ofClass(new TestUnitId("org.example.ATest"), "org.example.ATest");
        WorkerPort workerPort = stubbedCapacityPort(
                new ResourceProfile(8, 8192L * 1024 * 1024),
                new ResourceProfile(1, 1024L * 1024 * 1024),
                (batch, projectPath, listener) -> {
                    WorkerId workerId = new WorkerId("worker-" + batch.id().value());
                    WorkerResult result = WorkerResult.completed(workerId, batch.id(),
                            List.of(TestResult.passed(unit.id(), Duration.ofMillis(1))), List.of(), Duration.ofMillis(1));
                    return handle(workerId, batch.id(), result);
                });
        RecordingReportingPort reportingPort = new RecordingReportingPort();

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(unit),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                reportingPort,
                NO_OP_TEST_HISTORY_PORT
        );

        ExecutionSummary summary = orchestrator.run(ExecutionRequest.of(Path.of("."), 7));

        assertEquals(1, summary.totalTests());
        assertTrue(summary.isSuccessful());
    }

    @Test
    void acceptsExactIntegerFeasibleWorkerRatioAtCapacityBoundary() {
        // 100 CPU cores total (memory left generous so CPU is the binding
        // dimension) and 10 CPU cores per worker: the usable-capacity/per-worker
        // ratio is exactly 9 (100 * 90 / 100 / 10 = 9) with no remainder in exact
        // arithmetic. This is precisely the shape of input a double-based
        // `usableCpuCores = total * (1 - 0.10)` followed by `Math.floor` would be
        // least trustworthy for, since it stakes the accept/reject decision on
        // floating-point rounding landing on the correct side of an exact integer.
        // The integer-arithmetic implementation must get this exactly right
        // regardless of how the underlying double rounding happens to fall.
        WorkerPort workerPort = stubbedCapacityPort(
                new ResourceProfile(100, 1_000_000L * 1024 * 1024),
                new ResourceProfile(10, 1024L * 1024 * 1024),
                (batch, projectPath, listener) -> {
                    throw new AssertionError("no batch should ever be submitted from this capacity-only check");
                });
        ProjectAnalysisPort projectAnalysisPort = mock(ProjectAnalysisPort.class);
        when(projectAnalysisPort.analyze(any())).thenReturn(ProjectMetadata.of(Path.of("."), "maven"));

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                projectAnalysisPort,
                metadata -> List.of(),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                new RecordingReportingPort(),
                NO_OP_TEST_HISTORY_PORT
        );

        ExecutionSummary summary = orchestrator.run(ExecutionRequest.of(Path.of("."), 9));

        assertTrue(summary.workerResults().isEmpty());
        assertTrue(summary.isSuccessful());
    }

    @Test
    void rejectsWithANonNumericRecommendationWhenNoWorkersAreFeasibleAtAll() {
        // 1 CPU core total but 2 CPU cores required per worker: even a single
        // worker cannot fit within the reserved safety margin, so
        // maxFeasibleWorkers computes to 0. ExecutionRequest enforces
        // maxParallelWorkers >= 1 everywhere, so "Reduce --max-workers to 0 or
        // fewer" would be an instruction the user could never follow — the
        // message must use a distinct wording instead.
        WorkerPort workerPort = stubbedCapacityPort(
                new ResourceProfile(1, 8192L * 1024 * 1024),
                new ResourceProfile(2, 1024L * 1024 * 1024),
                (batch, projectPath, listener) -> {
                    throw new AssertionError("no batch should ever be submitted when capacity is insufficient");
                });

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                new RecordingReportingPort(),
                NO_OP_TEST_HISTORY_PORT
        );

        InsufficientCapacityException exception = assertThrows(InsufficientCapacityException.class,
                () -> orchestrator.run(ExecutionRequest.of(Path.of("."), 1)));

        assertTrue(exception.getMessage().contains("Maximum feasible workers at this capacity: 0"));
        assertTrue(exception.getMessage().contains("cannot run any workers within the reserved safety margin"));
        assertFalse(exception.getMessage().contains("Reduce --max-workers to 0"));
    }

    @Test
    void proceedsNormallyWhenRequestedWorkersAreWithinFeasibleCapacity() {
        TestUnit unit = TestUnit.ofClass(new TestUnitId("org.example.ATest"), "org.example.ATest");
        WorkerPort workerPort = stubbedCapacityPort(
                new ResourceProfile(8, 8192L * 1024 * 1024),
                new ResourceProfile(1, 1024L * 1024 * 1024),
                (batch, projectPath, listener) -> {
                    WorkerId workerId = new WorkerId("worker-" + batch.id().value());
                    WorkerResult result = WorkerResult.completed(workerId, batch.id(),
                            List.of(TestResult.passed(unit.id(), Duration.ofMillis(1))), List.of(), Duration.ofMillis(1));
                    return handle(workerId, batch.id(), result);
                });
        RecordingReportingPort reportingPort = new RecordingReportingPort();

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(unit),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                reportingPort,
                NO_OP_TEST_HISTORY_PORT
        );

        ExecutionSummary summary = orchestrator.run(ExecutionRequest.of(Path.of("."), 2));

        assertEquals(1, summary.totalTests());
        assertTrue(summary.isSuccessful());
    }

    @Test
    void recordsFlattenedTestResultsToHistoryAfterASuccessfulRun() {
        TestUnit unitA = TestUnit.ofClass(new TestUnitId("org.example.ATest"), "org.example.ATest");
        TestUnit unitB = TestUnit.ofClass(new TestUnitId("org.example.BTest"), "org.example.BTest");
        Path projectPath = Path.of(".");

        WorkerPort workerPort = stubbedCapacityPort((batch, path, listener) -> {
            WorkerId workerId = new WorkerId("worker-" + batch.id().value());
            List<TestResult> testResults = batch.testUnits().stream()
                    .map(unit -> TestResult.passed(unit.id(), Duration.ofMillis(1)))
                    .toList();
            WorkerResult result = WorkerResult.completed(workerId, batch.id(), testResults, List.of(), Duration.ofMillis(1));
            return handle(workerId, batch.id(), result);
        });
        TestHistoryPort testHistoryPort = mock(TestHistoryPort.class);

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(unitA, unitB),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                new RecordingReportingPort(),
                testHistoryPort
        );

        orchestrator.run(ExecutionRequest.of(projectPath, 2));

        // ProjectMetadata.of(...) carries no attributes, so projectKeyOf(...)
        // falls back to the absolute, normalized project path -- see
        // ExecutionOrchestrator#projectKeyOf.
        String expectedProjectKey = projectPath.toAbsolutePath().normalize().toString();
        List<TestResult> expectedResults = List.of(
                TestResult.passed(unitA.id(), Duration.ofMillis(1)),
                TestResult.passed(unitB.id(), Duration.ofMillis(1)));
        verify(testHistoryPort).recordResults(expectedProjectKey, expectedResults);
    }

    @Test
    void aggregatesMethodLevelResultsFromASingleClassBeforeRecordingThemToHistory() {
        // Regression test for the granularity mismatch bug: a real worker
        // (via WorkerBatchResultAssembler) reports one TestResult per test
        // method, not per class, whenever a Surefire report is available.
        // History must still be recorded at class granularity so
        // HistoricalDurationStrategy's class-level lookups can ever match.
        TestUnit unit = TestUnit.ofClass(new TestUnitId("org.example.ATest"), "org.example.ATest");
        Path projectPath = Path.of(".");

        WorkerPort workerPort = stubbedCapacityPort((batch, path, listener) -> {
            WorkerId workerId = new WorkerId("worker-" + batch.id().value());
            List<TestResult> methodLevelResults = List.of(
                    TestResult.passed(new TestUnitId("org.example.ATest#methodOne"), Duration.ofMillis(3)),
                    TestResult.passed(new TestUnitId("org.example.ATest#methodTwo"), Duration.ofMillis(4)));
            WorkerResult result =
                    WorkerResult.completed(workerId, batch.id(), methodLevelResults, List.of(), Duration.ofMillis(7));
            return handle(workerId, batch.id(), result);
        });
        TestHistoryPort testHistoryPort = mock(TestHistoryPort.class);

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(unit),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                new RecordingReportingPort(),
                testHistoryPort
        );

        orchestrator.run(ExecutionRequest.of(projectPath, 2));

        String expectedProjectKey = projectPath.toAbsolutePath().normalize().toString();
        List<TestResult> expectedAggregatedResults = List.of(
                TestResult.passed(new TestUnitId("org.example.ATest"), Duration.ofMillis(7)));
        verify(testHistoryPort).recordResults(expectedProjectKey, expectedAggregatedResults);
    }

    @Test
    void recordsAnEmptyResultListToHistoryWhenNoTestsAreDiscovered() {
        Path projectPath = Path.of(".");
        WorkerPort workerPort = stubbedCapacityPort((batch, path, listener) -> {
            throw new AssertionError("no batch should ever be submitted when there are no tests");
        });
        TestHistoryPort testHistoryPort = mock(TestHistoryPort.class);

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(NO_OP_COVERAGE_MERGE_PORT),
                new RecordingReportingPort(),
                testHistoryPort
        );

        orchestrator.run(ExecutionRequest.of(projectPath, 4));

        // Recording must still happen -- with an empty list, not be skipped
        // entirely -- even when there were no tests to run at all.
        String expectedProjectKey = projectPath.toAbsolutePath().normalize().toString();
        verify(testHistoryPort).recordResults(expectedProjectKey, List.of());
    }

    private static WorkerPort.WorkerHandle handle(WorkerId workerId, BatchId batchId, WorkerResult result) {
        return new WorkerPort.WorkerHandle() {
            @Override
            public WorkerId workerId() {
                return workerId;
            }

            @Override
            public BatchId batchId() {
                return batchId;
            }

            @Override
            public CompletableFuture<WorkerResult> result() {
                return CompletableFuture.completedFuture(result);
            }

            @Override
            public void terminate() {
                // not exercised in this test
            }
        };
    }

    /**
     * Wraps a {@link SubmitStub} (the part of {@link WorkerPort} these tests
     * actually vary) into a full {@link WorkerPort}, reporting comfortably
     * feasible stub capacity (8 CPU cores / 8192 MB total, 1 core / 1024 MB
     * per worker) so tests unrelated to the capacity pre-flight check are
     * unaffected by its introduction.
     */
    private static WorkerPort stubbedCapacityPort(SubmitStub submit) {
        return stubbedCapacityPort(
                new ResourceProfile(8, 8192L * 1024 * 1024),
                new ResourceProfile(1, 1024L * 1024 * 1024),
                submit);
    }

    private static WorkerPort stubbedCapacityPort(
            ResourceProfile availableCapacity, ResourceProfile perWorkerCost, SubmitStub submit) {
        return new WorkerPort() {
            @Override
            public WorkerHandle submit(ExecutionBatch batch, Path projectPath, WorkerEventListener listener) {
                return submit.submit(batch, projectPath, listener);
            }

            @Override
            public ResourceProfile describeAvailableCapacity() {
                return availableCapacity;
            }

            @Override
            public ResourceProfile describePerWorkerCost() {
                return perWorkerCost;
            }
        };
    }

    @FunctionalInterface
    private interface SubmitStub {
        WorkerPort.WorkerHandle submit(ExecutionBatch batch, Path projectPath, WorkerPort.WorkerEventListener listener);
    }

    private static final class RecordingReportingPort implements ReportingPort {
        private final List<WorkerEvent> events = new ArrayList<>();
        private ExecutionSummary lastSummary;

        @Override
        public void onWorkerEvent(WorkerEvent event) {
            events.add(event);
        }

        @Override
        public void onExecutionSummary(ExecutionSummary summary) {
            this.lastSummary = summary;
        }
    }
}
