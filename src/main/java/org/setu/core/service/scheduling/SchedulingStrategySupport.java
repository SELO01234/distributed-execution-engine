package org.setu.core.service.scheduling;

import org.setu.core.domain.BatchId;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.TestUnit;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Argument validation and batch-list assembly shared by every {@link
 * SchedulingStrategy} implementation, so {@link EvenDistributionStrategy} and
 * {@link HistoricalDurationStrategy} enforce {@link
 * SchedulingStrategy#schedule}'s documented contract identically and never
 * drift apart on how a finished batch is named or built from its bucketed
 * test units.
 */
final class SchedulingStrategySupport {

    private SchedulingStrategySupport() {
    }

    /**
     * Validates {@code testUnits}, {@code workerCount}, and {@code
     * projectKey} against {@link SchedulingStrategy#schedule}'s documented
     * contract; every {@link SchedulingStrategy} implementation is expected
     * to call this first, before doing any scheduling work of its own.
     *
     * @throws NullPointerException     if {@code testUnits} or {@code
     *                                   projectKey} is {@code null}
     * @throws IllegalArgumentException if {@code testUnits} is empty or
     *                                   {@code workerCount} is less than 1
     */
    static void validateScheduleArguments(List<TestUnit> testUnits, int workerCount, String projectKey) {
        Objects.requireNonNull(testUnits, "testUnits must not be null");
        if (testUnits.isEmpty()) {
            throw new IllegalArgumentException("testUnits must not be empty");
        }
        if (workerCount < 1) {
            throw new IllegalArgumentException("workerCount must be at least 1");
        }
        Objects.requireNonNull(projectKey, "projectKey must not be null");
    }

    /**
     * Wraps each bucket in {@code buckets} into an {@link ExecutionBatch}
     * with a deterministic, 1-based {@code "batch-N"} id matching its
     * position.
     *
     * @param buckets each batch's test units, in final assignment order;
     *                never {@code null}
     * @return an immutable list of batches, one per bucket, in the same
     * order
     */
    static List<ExecutionBatch> toBatches(List<List<TestUnit>> buckets) {
        List<ExecutionBatch> batches = new ArrayList<>(buckets.size());
        for (int i = 0; i < buckets.size(); i++) {
            batches.add(new ExecutionBatch(new BatchId("batch-" + (i + 1)), buckets.get(i)));
        }
        return List.copyOf(batches);
    }
}
