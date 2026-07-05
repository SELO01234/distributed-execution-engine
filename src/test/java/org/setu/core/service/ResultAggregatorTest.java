package org.setu.core.service;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResultAggregatorTest {

    private final ResultAggregator aggregator = new ResultAggregator();

    @Test
    void ordersWorkerResultsByWorkerIdRegardlessOfInputOrder() {
        WorkerResult second = completed("worker-2", "batch-2");
        WorkerResult first = completed("worker-1", "batch-1");
        Instant startedAt = Instant.parse("2026-07-05T10:00:00Z");
        Instant finishedAt = Instant.parse("2026-07-05T10:05:00Z");

        ExecutionSummary summary = aggregator.aggregate(List.of(second, first), startedAt, finishedAt);

        assertEquals(List.of(first, second), summary.workerResults());
    }

    @Test
    void carriesEveryCoverageReportThroughToTheSummary() {
        CoverageReportReference reportA = new CoverageReportReference(Path.of("worker-1.xml"), "jacoco-xml");
        CoverageReportReference reportB = new CoverageReportReference(Path.of("worker-2.xml"), "jacoco-xml");
        WorkerResult withCoverageA = WorkerResult.completed(new WorkerId("worker-1"), new BatchId("batch-1"),
                List.of(), List.of(reportA), Duration.ZERO);
        WorkerResult withCoverageB = WorkerResult.completed(new WorkerId("worker-2"), new BatchId("batch-2"),
                List.of(), List.of(reportB), Duration.ZERO);
        Instant now = Instant.now();

        ExecutionSummary summary = aggregator.aggregate(List.of(withCoverageA, withCoverageB), now, now);

        assertEquals(2, summary.coverageReports().size());
        assertTrue(summary.coverageReports().containsAll(List.of(reportA, reportB)));
    }

    private static WorkerResult completed(String workerId, String batchId) {
        TestUnitId unitId = new TestUnitId(batchId + "-unit");
        return WorkerResult.completed(new WorkerId(workerId), new BatchId(batchId),
                List.of(TestResult.passed(unitId, Duration.ofMillis(1))), List.of(), Duration.ofMillis(1));
    }
}
