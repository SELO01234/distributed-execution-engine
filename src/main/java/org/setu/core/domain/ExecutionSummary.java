package org.setu.core.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.ToLongFunction;

/**
 * The final, aggregated outcome of an entire execution across all workers.
 *
 * <p>This is the terminal model produced by the result aggregator: it merges
 * every {@link WorkerResult}, including any that crashed, into overall
 * pass/fail/skip counts and an overall success verdict. All counts are
 * derived from {@link #workerResults()} rather than stored redundantly, so
 * there is a single source of truth for what happened during the run.
 *
 * @param workerResults              the result reported by every worker
 *                                   involved in the run
 * @param startedAt                  when execution began
 * @param finishedAt                 when execution ended; must not precede
 *                                   {@code startedAt}
 * @param mergedCoverageReportOrNull the single coverage report produced by
 *                                   merging every worker's raw coverage data
 *                                   (see {@link #coverageReports()}), or
 *                                   {@code null} if the run produced no
 *                                   coverage data to merge (e.g. every
 *                                   worker crashed before running a test).
 *                                   Named with an explicit {@code OrNull}
 *                                   suffix, rather than following {@link
 *                                   WorkerResult#workerFailure} exactly,
 *                                   because a record's auto-generated
 *                                   accessor must return the component's own
 *                                   declared type — a component named
 *                                   identically to the public {@link
 *                                   #mergedCoverageReport()} accessor below
 *                                   could not also return {@link Optional}.
 *                                   Prefer that accessor; this component
 *                                   exists only to carry the nullable value.
 */
public record ExecutionSummary(
        List<WorkerResult> workerResults,
        Instant startedAt,
        Instant finishedAt,
        CoverageReportReference mergedCoverageReportOrNull
) {

    public ExecutionSummary {
        Objects.requireNonNull(workerResults, "workerResults must not be null");
        Objects.requireNonNull(startedAt, "startedAt must not be null");
        Objects.requireNonNull(finishedAt, "finishedAt must not be null");
        if (finishedAt.isBefore(startedAt)) {
            throw new IllegalArgumentException("finishedAt must not be before startedAt");
        }
        workerResults = List.copyOf(workerResults);
    }

    /**
     * @return the wall-clock duration of the entire execution
     */
    public Duration totalDuration() {
        return Duration.between(startedAt, finishedAt);
    }

    /**
     * @return the total number of test results collected across all workers
     */
    public int totalTests() {
        return workerResults.stream().mapToInt(result -> result.testResults().size()).sum();
    }

    public long passedCount() {
        return sumBy(WorkerResult::passedCount);
    }

    public long failedCount() {
        return sumBy(WorkerResult::failedCount);
    }

    public long skippedCount() {
        return sumBy(WorkerResult::skippedCount);
    }

    /**
     * @return the workers that terminated abnormally rather than completing
     * their assigned batch
     */
    public List<WorkerResult> crashedWorkers() {
        return workerResults.stream().filter(WorkerResult::isCrashed).toList();
    }

    /**
     * @return every coverage report produced across all workers, concatenated
     * into a single flat list — the raw material {@link #mergedCoverageReport()}
     * is built from, not a merged report itself. Kept around even once a
     * merge exists, as diagnostic/traceability information (e.g. to inspect
     * exactly which worker's data went into the merged result).
     */
    public List<CoverageReportReference> coverageReports() {
        return workerResults.stream()
                .flatMap(result -> result.coverageReports().stream())
                .toList();
    }

    /**
     * @return the single coverage report produced by merging every worker's
     * raw coverage data (see {@link #coverageReports()}) through a {@link
     * org.setu.core.ports.out.CoverageMergePort}, or empty if the run
     * produced no coverage data to merge
     */
    public Optional<CoverageReportReference> mergedCoverageReport() {
        return Optional.ofNullable(mergedCoverageReportOrNull);
    }

    /**
     * @return {@code true} only if every worker completed without crashing
     * and no test failed
     */
    public boolean isSuccessful() {
        return failedCount() == 0 && crashedWorkers().isEmpty();
    }

    private long sumBy(ToLongFunction<WorkerResult> extractor) {
        return workerResults.stream().mapToLong(extractor).sum();
    }
}
