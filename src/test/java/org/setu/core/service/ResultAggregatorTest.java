package org.setu.core.service;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.ports.out.CoverageMergePort;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResultAggregatorTest {

    private final CoverageMergePort coverageMergePort = mock(CoverageMergePort.class);
    private final ResultAggregator aggregator = new ResultAggregator(coverageMergePort);
    private final Path projectPath = Path.of("some", "project");

    @Test
    void ordersWorkerResultsByWorkerIdRegardlessOfInputOrder() {
        WorkerResult second = completed("worker-2", "batch-2");
        WorkerResult first = completed("worker-1", "batch-1");
        Instant startedAt = Instant.parse("2026-07-05T10:00:00Z");
        Instant finishedAt = Instant.parse("2026-07-05T10:05:00Z");

        ExecutionSummary summary = aggregator.aggregate(List.of(second, first), startedAt, finishedAt, projectPath);

        assertEquals(List.of(first, second), summary.workerResults());
    }

    @Test
    void carriesEveryRawCoverageReportThroughToTheSummaryRegardlessOfMerging() {
        CoverageReportReference reportA = new CoverageReportReference(Path.of("worker-1.exec"), "jacoco-exec");
        CoverageReportReference reportB = new CoverageReportReference(Path.of("worker-2.exec"), "jacoco-exec");
        WorkerResult withCoverageA = WorkerResult.completed(new WorkerId("worker-1"), new BatchId("batch-1"),
                List.of(), List.of(reportA), Duration.ZERO);
        WorkerResult withCoverageB = WorkerResult.completed(new WorkerId("worker-2"), new BatchId("batch-2"),
                List.of(), List.of(reportB), Duration.ZERO);
        when(coverageMergePort.merge(any(), any(), any())).thenReturn(Optional.empty());
        Instant now = Instant.now();

        ExecutionSummary summary = aggregator.aggregate(List.of(withCoverageA, withCoverageB), now, now, projectPath);

        assertEquals(2, summary.coverageReports().size());
        assertTrue(summary.coverageReports().containsAll(List.of(reportA, reportB)));
    }

    @Test
    void neverCallsTheMergePortAndLeavesMergedCoverageReportEmptyWhenNoWorkerProducedCoverage() {
        WorkerResult withoutCoverage = completed("worker-1", "batch-1");
        Instant now = Instant.now();

        ExecutionSummary summary = aggregator.aggregate(List.of(withoutCoverage), now, now, projectPath);

        assertTrue(summary.mergedCoverageReport().isEmpty());
        verify(coverageMergePort, never()).merge(any(), any(), any());
    }

    @Test
    void callsTheMergePortWithTheRawReportsCanonicalClassesDirectoryAndProjectRootWhenCoverageExists() {
        CoverageReportReference reportA = new CoverageReportReference(Path.of("worker-1.exec"), "jacoco-exec");
        WorkerResult withCoverage = WorkerResult.completed(new WorkerId("worker-1"), new BatchId("batch-1"),
                List.of(), List.of(reportA), Duration.ZERO);
        CoverageReportReference merged = new CoverageReportReference(Path.of("jacoco.xml"), "jacoco-xml");
        Path expectedClassesDirectory = projectPath.resolve(ResultAggregator.COVERAGE_CLASSES_DIRECTORY);
        when(coverageMergePort.merge(List.of(reportA), expectedClassesDirectory, projectPath))
                .thenReturn(Optional.of(merged));
        Instant now = Instant.now();

        ExecutionSummary summary = aggregator.aggregate(List.of(withCoverage), now, now, projectPath);

        assertEquals(Optional.of(merged), summary.mergedCoverageReport());
        verify(coverageMergePort).merge(eq(List.of(reportA)), eq(expectedClassesDirectory), eq(projectPath));
    }

    @Test
    void leavesMergedCoverageReportEmptyWhenTheMergePortReportsNothingToMerge() {
        CoverageReportReference reportA = new CoverageReportReference(Path.of("worker-1.exec"), "jacoco-exec");
        WorkerResult withCoverage = WorkerResult.completed(new WorkerId("worker-1"), new BatchId("batch-1"),
                List.of(), List.of(reportA), Duration.ZERO);
        when(coverageMergePort.merge(any(), any(), any())).thenReturn(Optional.empty());
        Instant now = Instant.now();

        ExecutionSummary summary = aggregator.aggregate(List.of(withCoverage), now, now, projectPath);

        assertFalse(summary.mergedCoverageReport().isPresent());
    }

    private static WorkerResult completed(String workerId, String batchId) {
        TestUnitId unitId = new TestUnitId(batchId + "-unit");
        return WorkerResult.completed(new WorkerId(workerId), new BatchId(batchId),
                List.of(TestResult.passed(unitId, Duration.ofMillis(1))), List.of(), Duration.ofMillis(1));
    }
}
