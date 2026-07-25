package org.setu.core.domain;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The outcome of a single worker's execution of an {@link ExecutionBatch}.
 *
 * <p>A worker can finish in one of two shapes, both represented by this same
 * model rather than by a separate type, since the result aggregator must
 * handle both uniformly when producing an {@link ExecutionSummary}:
 * <ul>
 *     <li><b>Completed</b> — the worker ran its assigned tests to
 *     completion. {@link #workerFailure()} is empty, and {@link #testResults()}
 *     is expected to hold one {@link TestResult} per test unit in the batch —
 *     this is the caller's responsibility to guarantee via {@link #completed}
 *     and is not enforced here, since a {@code WorkerResult} has no reference
 *     back to the originating {@link ExecutionBatch} to validate against.</li>
 *     <li><b>Crashed</b> — the worker terminated abnormally (e.g. container
 *     crash, OOM) before finishing its batch. {@link #workerFailure()} is
 *     present, and {@link #testResults()} holds whatever results were
 *     collected before the crash (possibly empty).</li>
 * </ul>
 * This distinction is what allows the system to collect failures and
 * continue remaining workers rather than aborting the whole execution.
 *
 * @param workerId        the worker that produced this result
 * @param batchId         the batch this worker was assigned
 * @param testResults     per-test outcomes collected before completion or
 *                        crash; never {@code null}
 * @param coverageReports coverage reports produced by this worker, to be
 *                        merged by the result aggregator; never {@code null}
 * @param duration        how long the worker ran before finishing or crashing
 * @param workerFailure   present only when the worker crashed independently
 *                        of any individual test outcome
 */
public record WorkerResult(
        WorkerId workerId,
        BatchId batchId,
        List<TestResult> testResults,
        List<CoverageReportReference> coverageReports,
        Duration duration,
        FailureDetail workerFailure
) {

    public WorkerResult {
        Objects.requireNonNull(workerId, "workerId must not be null");
        Objects.requireNonNull(batchId, "batchId must not be null");
        Objects.requireNonNull(testResults, "testResults must not be null");
        Objects.requireNonNull(duration, "duration must not be null");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
        testResults = List.copyOf(testResults);
        coverageReports = coverageReports == null ? List.of() : List.copyOf(coverageReports);
    }

    /**
     * Creates the result of a worker that ran to completion.
     */
    public static WorkerResult completed(
            WorkerId workerId,
            BatchId batchId,
            List<TestResult> testResults,
            List<CoverageReportReference> coverageReports,
            Duration duration
    ) {
        return new WorkerResult(workerId, batchId, testResults, coverageReports, duration, null);
    }

    /**
     * Creates the result of a worker that crashed before completing its
     * batch, optionally carrying whatever partial results it managed to
     * report first.
     *
     * <p>Delegates to {@link #crashed(WorkerId, BatchId, List, List, Duration,
     * FailureDetail)} with no coverage reports. This overload exists purely
     * for source compatibility with the many crash sites (worker-manager
     * timeout/failure handling, Docker adapter crash paths, tests) that were
     * written before crashed workers were known to be able to produce
     * partial coverage — none of those callers have coverage data on hand,
     * so forcing them to pass {@code List.of()} explicitly would be noise
     * rather than information.
     */
    public static WorkerResult crashed(
            WorkerId workerId,
            BatchId batchId,
            List<TestResult> partialResults,
            Duration duration,
            FailureDetail failure
    ) {
        return crashed(workerId, batchId, partialResults, List.of(), duration, failure);
    }

    /**
     * Creates the result of a worker that crashed before completing its
     * batch, additionally carrying whatever coverage reports it managed to
     * flush before terminating.
     *
     * <p>A worker that is asked to terminate (or that crashes mid-run) may
     * still have written legitimate, usable coverage data for the tests it
     * did complete — crashing and "produced no coverage" are independent
     * facts, so this overload lets a caller that has coverage data in hand
     * (e.g. an adapter reading whatever coverage artifacts survived a
     * termination) attach it to the crash result through the same
     * designated construction path as every other {@code WorkerResult},
     * rather than reaching past this factory to the canonical record
     * constructor.
     */
    public static WorkerResult crashed(
            WorkerId workerId,
            BatchId batchId,
            List<TestResult> partialResults,
            List<CoverageReportReference> coverageReports,
            Duration duration,
            FailureDetail failure
    ) {
        return new WorkerResult(workerId, batchId, partialResults, coverageReports, duration,
                Objects.requireNonNull(failure, "failure must not be null"));
    }

    /**
     * @return {@code true} if the worker terminated abnormally, independent
     * of individual test outcomes
     */
    public boolean isCrashed() {
        return workerFailure != null;
    }

    /**
     * @return the worker-level failure detail, if the worker crashed
     */
    public Optional<FailureDetail> workerFailureDetail() {
        return Optional.ofNullable(workerFailure);
    }

    /**
     * @return {@code true} if the worker completed without crashing and
     * every collected test result passed
     */
    public boolean isSuccessful() {
        return !isCrashed() && failedCount() == 0;
    }

    public long passedCount() {
        return countBy(TestOutcome.PASSED);
    }

    public long failedCount() {
        return countBy(TestOutcome.FAILED);
    }

    public long skippedCount() {
        return countBy(TestOutcome.SKIPPED);
    }

    private long countBy(TestOutcome outcome) {
        return testResults.stream().filter(result -> result.outcome() == outcome).count();
    }
}
