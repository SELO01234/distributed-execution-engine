package org.setu.core.service.scheduling;

import org.setu.core.domain.BatchId;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.TestUnit;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Distributes test units across batches round-robin, by count alone, so
 * batch sizes differ by at most one test unit.
 *
 * <p>This is the simplest possible {@link SchedulingStrategy}: it has no
 * notion of how long a test takes, what Spring context it needs, or what
 * resources it consumes — it only balances the number of test units per
 * batch. It is the current default and the baseline the smarter,
 * not-yet-implemented strategies (historical duration balancing, etc.) will
 * be measured against.
 */
public final class EvenDistributionStrategy implements SchedulingStrategy {

    @Override
    public List<ExecutionBatch> schedule(List<TestUnit> testUnits, int workerCount) {
        Objects.requireNonNull(testUnits, "testUnits must not be null");
        if (testUnits.isEmpty()) {
            throw new IllegalArgumentException("testUnits must not be empty");
        }
        if (workerCount < 1) {
            throw new IllegalArgumentException("workerCount must be at least 1");
        }

        int batchCount = Math.min(workerCount, testUnits.size());
        List<List<TestUnit>> buckets = new ArrayList<>(batchCount);
        for (int i = 0; i < batchCount; i++) {
            buckets.add(new ArrayList<>());
        }
        for (int i = 0; i < testUnits.size(); i++) {
            buckets.get(i % batchCount).add(testUnits.get(i));
        }

        List<ExecutionBatch> batches = new ArrayList<>(batchCount);
        for (int i = 0; i < batchCount; i++) {
            batches.add(new ExecutionBatch(new BatchId("batch-" + (i + 1)), buckets.get(i)));
        }
        return List.copyOf(batches);
    }
}
