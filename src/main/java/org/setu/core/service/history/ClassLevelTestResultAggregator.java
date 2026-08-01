package org.setu.core.service.history;

import org.setu.core.domain.TestOutcome;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Collapses possibly method-level {@link TestResult}s down to one result per
 * test class, so they can be safely handed to {@link
 * org.setu.core.ports.out.TestHistoryPort#recordResults}.
 *
 * <p>This bridges a granularity mismatch between two parts of the core that
 * intentionally disagree about what a "test" is. A worker's raw results
 * (assembled adapter-side from a real Surefire report) are reported one
 * {@link TestResult} per test <em>method</em> — e.g. {@code
 * "org.example.ATest#methodOne"} — because that level of detail is exactly
 * what the console renderer needs to show. But {@code
 * core.service.scheduling.HistoricalDurationStrategy} looks up average
 * durations keyed by class-level {@link TestUnitId}s, because a {@link
 * org.setu.core.domain.TestUnit}, as minted by discovery and grouped into
 * batches, is always class-level. Recording method-level results directly
 * into history means every lookup key HistoricalDurationStrategy ever forms
 * is class-level while every key ever recorded is method-level — the two
 * vocabularies never intersect, so history is written but never read. This
 * aggregator is the one place that translates from the method-level
 * vocabulary results are reported in back to the class-level vocabulary
 * history is keyed by.
 *
 * <p>Stateless and dependency-free: exposed as a single static method rather
 * than an instantiable service, since there is no configuration or
 * collaborator that would ever vary between call sites.
 */
public final class ClassLevelTestResultAggregator {

    private ClassLevelTestResultAggregator() {
        // Not instantiable -- see class Javadoc for why this is a pure
        // static utility rather than an injected service.
    }

    /**
     * Groups {@code testResults} by their {@link TestUnitId#classLevelId()}
     * and reduces each group to a single, class-level {@link TestResult}.
     *
     * <p>Grouping preserves first-seen class order (via a {@link
     * LinkedHashMap}) so the output is deterministic and does not depend on
     * hash-iteration order, matching this codebase's preference for
     * reproducible execution.
     *
     * <p>Per class group:
     * <ul>
     *     <li><b>duration</b> is the sum of every method result's duration
     *     in the group, representing that class's total wall-clock cost --
     *     the figure {@code HistoricalDurationStrategy} actually needs,
     *     since JUnit runs a class's methods sequentially by default. A max
     *     or average would understate the true cost of scheduling that
     *     class as a unit.</li>
     *     <li><b>outcome</b> is decided by precedence, most-significant
     *     first:
     *     <ol>
     *         <li>{@code FAILED}, if any method result failed -- a class
     *         with any failing method must never be reported as anything
     *         but failed. The first failing result in input order supplies
     *         the failure detail; there is no meaningful ranking between
     *         failures, so "first" is the simplest deterministic choice.</li>
     *         <li>{@code SKIPPED}, if every method result was skipped --
     *         only true when the whole class was skipped.</li>
     *         <li>{@code PASSED}, otherwise (all passed, or a mix of passed
     *         and skipped with no failures) -- a partially skipped class
     *         still ran and passed the parts it ran.</li>
     *     </ol>
     *     </li>
     * </ul>
     *
     * @param testResults the raw results to collapse, at any mix of class-
     *                     or method-level granularity (a class-level id with
     *                     no {@code #method} suffix simply forms its own
     *                     group of one, unchanged)
     * @return one aggregated, class-level {@link TestResult} per distinct
     * class found in {@code testResults}, in first-seen order; empty if
     * {@code testResults} is empty
     */
    public static List<TestResult> aggregate(List<TestResult> testResults) {
        Objects.requireNonNull(testResults, "testResults must not be null");

        Map<TestUnitId, List<TestResult>> byClass = new LinkedHashMap<>();
        for (TestResult result : testResults) {
            byClass.computeIfAbsent(result.testUnitId().classLevelId(), id -> new ArrayList<>())
                    .add(result);
        }

        List<TestResult> aggregated = new ArrayList<>(byClass.size());
        for (Map.Entry<TestUnitId, List<TestResult>> entry : byClass.entrySet()) {
            aggregated.add(aggregateClassGroup(entry.getKey(), entry.getValue()));
        }
        return aggregated;
    }

    private static TestResult aggregateClassGroup(TestUnitId classId, List<TestResult> groupResults) {
        Duration totalDuration = Duration.ZERO;
        TestResult firstFailure = null;
        boolean allSkipped = true;

        for (TestResult result : groupResults) {
            totalDuration = totalDuration.plus(result.duration());
            if (result.isFailure()) {
                allSkipped = false;
                if (firstFailure == null) {
                    firstFailure = result;
                }
            } else if (result.outcome() != TestOutcome.SKIPPED) {
                allSkipped = false;
            }
        }

        if (firstFailure != null) {
            return TestResult.failed(classId, totalDuration, firstFailure.failure());
        }
        if (allSkipped) {
            return TestResult.skipped(classId);
        }
        return TestResult.passed(classId, totalDuration);
    }
}
