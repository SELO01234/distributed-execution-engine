package org.setu.core.service;

import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.TestUnit;
import org.setu.core.service.scheduling.SchedulingStrategy;

import java.util.List;
import java.util.Objects;

/**
 * Divides discovered test units into execution batches and decides worker
 * allocation.
 *
 * <p>Per CLAUDE.md, this is "the heart of the system", but it must never
 * know how workers are actually executed — it has no dependency on
 * {@link org.setu.core.ports.out.WorkerPort} or any execution technology,
 * only on domain types. The actual balancing algorithm is fully delegated to
 * a pluggable {@link SchedulingStrategy}, so this engine stays a thin,
 * stable coordinator regardless of which strategy is configured.
 */
public final class SchedulingEngine {

    private final SchedulingStrategy strategy;

    public SchedulingEngine(SchedulingStrategy strategy) {
        this.strategy = Objects.requireNonNull(strategy, "strategy must not be null");
    }

    /**
     * Groups {@code testUnits} into batches for up to {@code maxWorkers}
     * workers, using this engine's configured {@link SchedulingStrategy}.
     *
     * @param testUnits  the discovered test units to schedule; must not be
     *                   empty (callers should short-circuit before calling
     *                   this when a project genuinely has no tests)
     * @param maxWorkers the maximum number of workers available; at least 1
     * @param projectKey the opaque, caller-derived identifier scoping this
     *                   scheduling decision to a single project, passed
     *                   through unchanged to the configured strategy
     * @return the resulting execution batches
     */
    public List<ExecutionBatch> createBatches(List<TestUnit> testUnits, int maxWorkers, String projectKey) {
        Objects.requireNonNull(testUnits, "testUnits must not be null");
        if (testUnits.isEmpty()) {
            throw new IllegalArgumentException("testUnits must not be empty");
        }
        if (maxWorkers < 1) {
            throw new IllegalArgumentException("maxWorkers must be at least 1");
        }
        Objects.requireNonNull(projectKey, "projectKey must not be null");
        return strategy.schedule(testUnits, maxWorkers, projectKey);
    }
}
