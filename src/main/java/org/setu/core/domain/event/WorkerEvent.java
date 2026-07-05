package org.setu.core.domain.event;

import org.setu.core.domain.BatchId;
import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;

import java.time.Instant;
import java.util.Objects;

/**
 * A structured event emitted by a worker while it executes an
 * {@link org.setu.core.domain.ExecutionBatch}.
 *
 * <p>Workers never write to the console directly; instead they emit a stream
 * of these events, which flow to a {@code ReportingPort} output adapter
 * (e.g. the console renderer) responsible for all presentation. This keeps
 * the core free of any rendering or formatting concerns.
 *
 * <p>Every variant is timestamped and attributed to a worker id, per the
 * project's logging philosophy. Implementations are exhaustive: consumers
 * (such as a future {@code ReportingPort} adapter) can switch over every
 * permitted type without a default case.
 */
public sealed interface WorkerEvent {

    /**
     * @return the worker that emitted this event
     */
    WorkerId workerId();

    /**
     * @return when this event occurred
     */
    Instant timestamp();

    /**
     * Emitted once, when a worker begins executing its assigned batch.
     *
     * @param batchId the batch the worker was assigned
     */
    record Started(WorkerId workerId, Instant timestamp, BatchId batchId) implements WorkerEvent {
        public Started {
            Objects.requireNonNull(workerId, "workerId must not be null");
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(batchId, "batchId must not be null");
        }
    }

    /**
     * Emitted periodically to report how far a worker has progressed through
     * its assigned batch.
     *
     * @param completedTests the number of test units finished so far
     * @param totalTests     the total number of test units in the batch
     */
    record Progress(WorkerId workerId, Instant timestamp, int completedTests, int totalTests) implements WorkerEvent {
        public Progress {
            Objects.requireNonNull(workerId, "workerId must not be null");
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            if (totalTests < 0) {
                throw new IllegalArgumentException("totalTests must not be negative");
            }
            if (completedTests < 0 || completedTests > totalTests) {
                throw new IllegalArgumentException("completedTests must be between 0 and totalTests");
            }
        }
    }

    /**
     * Carries a single line of raw log output produced by a worker while
     * running its tests, to be streamed live and preserved after execution.
     *
     * @param line the raw log line, unformatted
     */
    record LogOutput(WorkerId workerId, Instant timestamp, String line) implements WorkerEvent {
        public LogOutput {
            Objects.requireNonNull(workerId, "workerId must not be null");
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(line, "line must not be null");
        }
    }

    /**
     * Emitted when a single test unit finishes running, carrying its outcome.
     *
     * @param result the outcome of the completed test
     */
    record TestCompleted(WorkerId workerId, Instant timestamp, TestResult result) implements WorkerEvent {
        public TestCompleted {
            Objects.requireNonNull(workerId, "workerId must not be null");
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(result, "result must not be null");
        }
    }

    /**
     * Emitted when the worker itself fails independently of any single
     * test's outcome (e.g. the container crashes or is killed).
     *
     * <p>This is distinct from a test failing: an individual failing test is
     * reported via {@link TestCompleted} carrying a {@link TestResult} with
     * outcome {@code FAILED}. This event instead signals that the worker
     * cannot continue running its batch at all.
     *
     * @param detail the worker-level failure detail
     */
    record Failure(WorkerId workerId, Instant timestamp, FailureDetail detail) implements WorkerEvent {
        public Failure {
            Objects.requireNonNull(workerId, "workerId must not be null");
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(detail, "detail must not be null");
        }
    }

    /**
     * Emitted when a worker produces a coverage report, to be merged by the
     * result aggregator.
     *
     * @param report a reference to the produced coverage report
     */
    record CoverageGenerated(WorkerId workerId, Instant timestamp, CoverageReportReference report) implements WorkerEvent {
        public CoverageGenerated {
            Objects.requireNonNull(workerId, "workerId must not be null");
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(report, "report must not be null");
        }
    }

    /**
     * Emitted once, when a worker has finished its involvement in the
     * execution, whether it completed its batch or crashed beforehand.
     *
     * @param result the worker's final result
     */
    record Finished(WorkerId workerId, Instant timestamp, WorkerResult result) implements WorkerEvent {
        public Finished {
            Objects.requireNonNull(workerId, "workerId must not be null");
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(result, "result must not be null");
        }
    }
}
