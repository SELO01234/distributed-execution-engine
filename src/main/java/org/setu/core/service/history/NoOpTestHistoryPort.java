package org.setu.core.service.history;

import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;
import org.setu.core.ports.out.TestHistoryPort;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The default {@link TestHistoryPort} used when no history store is
 * configured, so the composition root always has a real port to inject into
 * {@code core.service.ExecutionOrchestrator} rather than leaving the
 * dependency nullable.
 *
 * <p>Mirrors how {@code core.service.scheduling.EvenDistributionStrategy} is
 * already the "do nothing clever" default {@link
 * org.setu.core.service.scheduling.SchedulingStrategy}: this port simply
 * reports that nothing is known and discards everything it is asked to
 * record, so a scheduling strategy that consults it (e.g. {@code
 * HistoricalDurationStrategy}) transparently degrades to its cold-start
 * fallback behavior, and a run that has no history store still completes
 * normally with no persisted side effects.
 */
public final class NoOpTestHistoryPort implements TestHistoryPort {

    /**
     * Always reports that nothing is known, regardless of {@code
     * testUnitIds} — there is no store to consult.
     *
     * @param projectKey  ignored
     * @param testUnitIds ignored
     * @return an empty map
     */
    @Override
    public Map<TestUnitId, Duration> averageDurations(String projectKey, List<TestUnitId> testUnitIds) {
        return Map.of();
    }

    /**
     * Discards {@code testResults} without recording them — there is no
     * store to persist to.
     *
     * @param projectKey  ignored
     * @param testResults ignored
     */
    @Override
    public void recordResults(String projectKey, List<TestResult> testResults) {
        // Intentionally does nothing: no history store is configured.
    }
}
