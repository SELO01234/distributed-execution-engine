package org.setu.core.service;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.ExecutionRequest;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.ports.out.ReportingPort;
import org.setu.core.ports.out.WorkerPort;
import org.setu.core.service.scheduling.EvenDistributionStrategy;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecutionOrchestratorTest {

    @Test
    void shortCircuitsWithAnEmptySuccessfulSummaryWhenNoTestsAreDiscovered() {
        List<ExecutionBatch> submittedBatches = new ArrayList<>();
        WorkerPort workerPort = (batch, projectPath, listener) -> {
            submittedBatches.add(batch);
            throw new AssertionError("no batch should ever be submitted when there are no tests");
        };
        RecordingReportingPort reportingPort = new RecordingReportingPort();

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(),
                reportingPort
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
        WorkerPort workerPort = (batch, projectPath, listener) -> {
            WorkerId workerId = new WorkerId("worker-" + batch.id().value());
            listener.onWorkerEvent(new WorkerEvent.Started(workerId, Instant.now(), batch.id()));
            List<TestResult> testResults = batch.testUnits().stream()
                    .map(unit -> TestResult.passed(unit.id(), Duration.ofMillis(1)))
                    .toList();
            WorkerResult result = WorkerResult.completed(workerId, batch.id(), testResults, List.of(), Duration.ofMillis(1));
            return handle(workerId, batch.id(), result);
        };

        ExecutionOrchestrator orchestrator = new ExecutionOrchestrator(
                path -> ProjectMetadata.of(path, "maven"),
                metadata -> List.of(unitA, unitB),
                new SchedulingEngine(new EvenDistributionStrategy()),
                new WorkerManager(workerPort),
                new ResultAggregator(),
                reportingPort
        );

        ExecutionSummary summary = orchestrator.run(ExecutionRequest.of(Path.of("."), 2));

        assertEquals(2, summary.totalTests());
        assertTrue(summary.isSuccessful());
        assertFalse(reportingPort.events.isEmpty());
        assertSame(summary, reportingPort.lastSummary);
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
