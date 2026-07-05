package org.setu.core.domain;

import java.util.List;

/**
 * A group of {@link TestUnit}s assigned together to be executed by a single
 * worker.
 *
 * <p>Batches are the unit of work handed off from the scheduling engine to
 * the worker manager. The scheduling engine decides batch composition
 * (evenly, by historical duration, by Spring context, etc.); this model only
 * carries the resulting grouping, with no knowledge of how it was formed or
 * how it will be executed.
 *
 * @param id        the unique identifier of this batch
 * @param testUnits the test units assigned to this batch, in execution order;
 *                  must contain at least one element
 */
public record ExecutionBatch(BatchId id, List<TestUnit> testUnits) {

    public ExecutionBatch {
        if (id == null) {
            throw new IllegalArgumentException("id must not be null");
        }
        if (testUnits == null || testUnits.isEmpty()) {
            throw new IllegalArgumentException("ExecutionBatch must contain at least one TestUnit");
        }
        testUnits = List.copyOf(testUnits);
    }

    /**
     * @return the number of test units in this batch
     */
    public int size() {
        return testUnits.size();
    }
}
