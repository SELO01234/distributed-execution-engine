package org.setu.core.service.scheduling;

import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;
import org.setu.core.ports.out.TestHistoryPort;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;

/**
 * Balances batches by each test unit's actual historical execution duration,
 * rather than by count alone (contrast {@link EvenDistributionStrategy}).
 *
 * <p>Per CLAUDE.md's roadmap, "historical duration balancing" is a planned
 * scheduling strategy; this is its implementation. It consults a {@link
 * TestHistoryPort} for previously observed average durations, fills in
 * whatever is missing (new tests, or a cold start with no history at all),
 * and then bin-packs test units into batches using the classic
 * longest-processing-time-first (LPT) multiprocessor scheduling heuristic:
 * process test units from longest to shortest, always adding the next one to
 * whichever batch currently has the smallest running total duration. This is
 * a well-known, easy-to-reason-about approximation to the (NP-hard) optimal
 * balanced partition, and it degrades gracefully to a roughly-even
 * distribution when no historical data is available yet.
 */
public final class HistoricalDurationStrategy implements SchedulingStrategy {

    /**
     * The flat per-test duration assumed when {@link TestHistoryPort} has no
     * historical data at all for the project being scheduled (a total cold
     * start, e.g. the very first run against a project). Every test is then
     * treated as equally expensive, so the LPT bin-pack below still runs
     * sensibly and degrades to a roughly-even distribution rather than
     * treating every test as free.
     */
    private static final Duration COLD_START_FALLBACK_DURATION = Duration.ofSeconds(1);

    private final TestHistoryPort testHistoryPort;

    public HistoricalDurationStrategy(TestHistoryPort testHistoryPort) {
        this.testHistoryPort = Objects.requireNonNull(testHistoryPort, "testHistoryPort must not be null");
    }

    @Override
    public List<ExecutionBatch> schedule(List<TestUnit> testUnits, int workerCount, String projectKey) {
        SchedulingStrategySupport.validateScheduleArguments(testUnits, workerCount, projectKey);

        List<TestUnitId> testUnitIds = testUnits.stream().map(TestUnit::id).toList();
        Map<TestUnitId, Duration> knownDurations = testHistoryPort.averageDurations(projectKey, testUnitIds);
        Duration missingUnitFallback = fallbackForMissingUnits(knownDurations);

        List<TestUnit> sortedByDurationDescending = new ArrayList<>(testUnits);
        sortedByDurationDescending.sort(
                Comparator.comparing((TestUnit unit) -> resolveDuration(unit, knownDurations, missingUnitFallback))
                        .reversed());

        int batchCount = Math.min(workerCount, testUnits.size());
        List<List<TestUnit>> buckets = new ArrayList<>(batchCount);
        for (int i = 0; i < batchCount; i++) {
            buckets.add(new ArrayList<>());
        }

        // Seed every batch with exactly one of the longest test units first.
        // This guarantees every batch ends up non-empty regardless of how the
        // remaining durations happen to compare (including degenerate ties,
        // e.g. several tests all resolving to the same duration), which a
        // pure "always pick whichever batch is currently lightest" approach
        // starting from all-zero totals cannot guarantee on its own.
        PriorityQueue<BatchLoad> loadsByRunningTotal = new PriorityQueue<>(
                batchCount, Comparator.comparing(BatchLoad::runningTotal));
        for (int i = 0; i < batchCount; i++) {
            TestUnit unit = sortedByDurationDescending.get(i);
            buckets.get(i).add(unit);
            loadsByRunningTotal.add(new BatchLoad(i, resolveDuration(unit, knownDurations, missingUnitFallback)));
        }

        // Remaining (shorter) test units each go to whichever batch currently
        // carries the smallest running total — the classic LPT assignment
        // step, now operating over batches that are all already non-empty.
        for (int i = batchCount; i < sortedByDurationDescending.size(); i++) {
            TestUnit unit = sortedByDurationDescending.get(i);
            BatchLoad lightest = loadsByRunningTotal.poll();
            buckets.get(lightest.batchIndex()).add(unit);
            Duration unitDuration = resolveDuration(unit, knownDurations, missingUnitFallback);
            loadsByRunningTotal.add(new BatchLoad(lightest.batchIndex(), lightest.runningTotal().plus(unitDuration)));
        }

        return SchedulingStrategySupport.toBatches(buckets);
    }

    /**
     * Computes the duration to use for any test unit missing from {@code
     * knownDurations}: the average of the durations that *are* known, or —
     * if nothing at all is known yet — {@link #COLD_START_FALLBACK_DURATION}.
     *
     * @param knownDurations the durations {@link TestHistoryPort} was able to
     *                       report; may be empty, but never {@code null}
     * @return the duration to assume for any test unit with no historical
     * record of its own
     */
    private static Duration fallbackForMissingUnits(Map<TestUnitId, Duration> knownDurations) {
        if (knownDurations.isEmpty()) {
            return COLD_START_FALLBACK_DURATION;
        }
        long averageMillis = knownDurations.values().stream()
                .mapToLong(Duration::toMillis)
                .sum() / knownDurations.size();
        return Duration.ofMillis(averageMillis);
    }

    /**
     * @return {@code unit}'s known historical duration, or {@code
     * missingUnitFallback} if it has no historical record
     */
    private static Duration resolveDuration(
            TestUnit unit, Map<TestUnitId, Duration> knownDurations, Duration missingUnitFallback) {
        return knownDurations.getOrDefault(unit.id(), missingUnitFallback);
    }

    /**
     * The running total duration accumulated so far for one in-progress
     * batch, identified by its position ({@code batchIndex}) in the batch
     * list being built.
     */
    private record BatchLoad(int batchIndex, Duration runningTotal) {
    }
}
