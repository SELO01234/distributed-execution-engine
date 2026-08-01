package org.setu.core.service.scheduling;

import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.TestUnit;

import java.util.List;

/**
 * A pluggable algorithm for grouping discovered test units into execution
 * batches.
 *
 * <p>{@link org.setu.core.service.SchedulingEngine} delegates all
 * batch-composition decisions to an instance of this interface, so new
 * balancing algorithms (historical duration balancing, Spring context-aware
 * grouping, resource-aware scheduling — see CLAUDE.md's roadmap) can be added
 * later purely by adding a new implementation, without changing the engine or
 * anything downstream of it. {@link EvenDistributionStrategy} (by count) and
 * {@link HistoricalDurationStrategy} (by historical duration) are implemented
 * so far; Spring context-aware and resource-aware grouping remain future
 * extension points.
 */
public interface SchedulingStrategy {

    /**
     * Groups {@code testUnits} into batches for {@code workerCount} workers.
     *
     * @param testUnits   the discovered test units to schedule; never empty
     * @param workerCount the maximum number of workers available to run
     *                    batches in parallel; at least 1
     * @param projectKey  the opaque, caller-derived identifier scoping this
     *                    scheduling decision to a single project — passed
     *                    through unchanged from {@link
     *                    org.setu.core.service.SchedulingEngine#createBatches}.
     *                    Strategies with no notion of per-project state (e.g.
     *                    {@link EvenDistributionStrategy}) simply ignore it;
     *                    strategies backed by a project-scoped store (e.g. a
     *                    historical-duration strategy) use it to look up the
     *                    right project's data
     * @return the resulting batches; every element of {@code testUnits}
     * appears in exactly one batch, and the number of batches never exceeds
     * {@code workerCount} (it may be fewer, e.g. when there are fewer test
     * units than workers)
     */
    List<ExecutionBatch> schedule(List<TestUnit> testUnits, int workerCount, String projectKey);
}
