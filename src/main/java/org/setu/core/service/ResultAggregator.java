package org.setu.core.service;

import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.WorkerResult;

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
 * presentation concern, only on domain types. Actual merging of per-test and
 * per-coverage-report data is largely already handled by
 * {@link ExecutionSummary} and {@link WorkerResult} deriving their totals on
 * demand; this aggregator's own responsibility is to assemble the final
 * worker-result collection deterministically before wrapping it, per
 * CLAUDE.md's "Deterministic Execution" principle — workers may finish in a
 * different order every run, so results are always sorted by worker id
 * before being handed to the summary.
 */
public final class ResultAggregator {

    /**
     * Produces the final execution summary from every worker's result.
     *
     * @param workerResults the result reported by each worker, in any order
     * @param startedAt     when execution began
     * @param finishedAt    when execution ended
     * @return the aggregated, deterministically-ordered summary
     */
    public ExecutionSummary aggregate(List<WorkerResult> workerResults, Instant startedAt, Instant finishedAt) {
        Objects.requireNonNull(workerResults, "workerResults must not be null");
        List<WorkerResult> deterministic = workerResults.stream()
                .sorted(Comparator.comparing(result -> result.workerId().value(), Comparator.naturalOrder()))
                .toList();
        return new ExecutionSummary(deterministic, startedAt, finishedAt);
    }
}
