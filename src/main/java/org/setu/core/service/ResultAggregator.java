package org.setu.core.service;

import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.WorkerResult;
import org.setu.core.ports.out.CoverageMergePort;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Merges every worker's results (including crashed and partial ones) and
 * coverage reports into a single, final {@link ExecutionSummary}.
 *
 * <p>Must be, and is, independent of console rendering: this class has no
 * dependency on {@link org.setu.core.ports.out.ReportingPort} or any
 * presentation concern, only on domain types and the {@link CoverageMergePort}
 * output port. Per-test totals are largely already handled by {@link
 * ExecutionSummary} and {@link WorkerResult} deriving them on demand; this
 * aggregator's own responsibilities are (1) to assemble the final
 * worker-result collection deterministically before wrapping it, per
 * CLAUDE.md's "Deterministic Execution" principle — workers may finish in a
 * different order every run, so results are always sorted by worker id
 * before being handed to the summary — and (2), when any worker produced
 * coverage data, to trigger the actual merge into a single report through
 * {@link CoverageMergePort}.
 */
public final class ResultAggregator {

    /**
     * The canonical location, relative to a project's root, where every
     * worker is expected to stage a copy of its compiled classes so they can
     * later be correlated against merged coverage data.
     *
     * <p>This is the exact path resolved against a run's project root and
     * passed as {@code classesDirectory} to {@link CoverageMergePort#merge},
     * so any adapter staging classes for merging (e.g. copying them out of a
     * worker container) must write to precisely this location under the
     * project root for the two sides to agree.
     */
    public static final Path COVERAGE_CLASSES_DIRECTORY = Path.of("target", "build-runner", "coverage-classes");

    private final CoverageMergePort coverageMergePort;

    public ResultAggregator(CoverageMergePort coverageMergePort) {
        this.coverageMergePort = Objects.requireNonNull(coverageMergePort, "coverageMergePort must not be null");
    }

    /**
     * Produces the final execution summary from every worker's result,
     * merging any coverage data they collectively produced.
     *
     * @param workerResults the result reported by each worker, in any order
     * @param startedAt     when execution began
     * @param finishedAt    when execution ended
     * @param projectPath   the root directory of the project under test;
     *                      used only to locate the canonical coverage
     *                      classes directory ({@link
     *                      #COVERAGE_CLASSES_DIRECTORY}) and to hand
     *                      {@link CoverageMergePort#merge} the project root
     *                      it needs to know where to write the merged report
     * @return the aggregated, deterministically-ordered summary, including a
     * merged coverage report if any worker produced coverage data
     */
    public ExecutionSummary aggregate(
            List<WorkerResult> workerResults, Instant startedAt, Instant finishedAt, Path projectPath
    ) {
        Objects.requireNonNull(workerResults, "workerResults must not be null");
        Objects.requireNonNull(projectPath, "projectPath must not be null");

        List<WorkerResult> deterministic = workerResults.stream()
                .sorted(Comparator.comparing(result -> result.workerId().value(), Comparator.naturalOrder()))
                .toList();

        List<CoverageReportReference> rawCoverageReports = deterministic.stream()
                .flatMap(result -> result.coverageReports().stream())
                .toList();

        // A project that produced no coverage data at all (e.g. every worker
        // crashed before running a test) has nothing to merge; skip calling
        // the port rather than making it handle an empty input on every run.
        CoverageReportReference mergedCoverageReport = null;
        if (!rawCoverageReports.isEmpty()) {
            Path classesDirectory = projectPath.resolve(COVERAGE_CLASSES_DIRECTORY);
            mergedCoverageReport = coverageMergePort
                    .merge(rawCoverageReports, classesDirectory, projectPath)
                    .orElse(null);
        }

        return new ExecutionSummary(deterministic, startedAt, finishedAt, mergedCoverageReport);
    }
}
