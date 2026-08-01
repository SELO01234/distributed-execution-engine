package org.setu.core.service.scheduling;

import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.TestUnit;

import java.util.ArrayList;
import java.util.List;

/**
 * Distributes test units across batches round-robin, by count alone, so
 * batch sizes differ by at most one test unit.
 *
 * <p>This is the simplest possible {@link SchedulingStrategy}: it has no
 * notion of how long a test takes, what Spring context it needs, or what
 * resources it consumes — it only balances the number of test units per
 * batch. It is the current default (used whenever no smarter strategy is
 * configured, e.g. {@link HistoricalDurationStrategy} with no history store
 * available) and the baseline other strategies are measured against.
 */
public final class EvenDistributionStrategy implements SchedulingStrategy {

    @Override
    public List<ExecutionBatch> schedule(List<TestUnit> testUnits, int workerCount, String projectKey) {
        SchedulingStrategySupport.validateScheduleArguments(testUnits, workerCount, projectKey);

        int batchCount = Math.min(workerCount, testUnits.size());
        List<List<TestUnit>> buckets = new ArrayList<>(batchCount);
        for (int i = 0; i < batchCount; i++) {
            buckets.add(new ArrayList<>());
        }
        for (int i = 0; i < testUnits.size(); i++) {
            buckets.get(i % batchCount).add(testUnits.get(i));
        }

        return SchedulingStrategySupport.toBatches(buckets);
    }
}
