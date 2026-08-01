package org.setu.core.service.scheduling;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;
import org.setu.core.ports.out.TestHistoryPort;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HistoricalDurationStrategyTest {

    private static final String PROJECT_KEY = "org.example:demo";

    @Test
    void balancesBatchesByKnownHistoricalDurationRatherThanCount() {
        // Classic LPT textbook case: {6, 5, 4, 3} seconds over 2 workers has a
        // perfectly balanced optimal split ({6, 3} and {5, 4}, both summing to
        // 9), which the naive round-robin EvenDistributionStrategy would miss
        // (it would pair by position: {6, 4} = 10 and {5, 3} = 8).
        TestUnit unit6 = testUnit("t-6s");
        TestUnit unit5 = testUnit("t-5s");
        TestUnit unit4 = testUnit("t-4s");
        TestUnit unit3 = testUnit("t-3s");
        List<TestUnit> units = List.of(unit6, unit5, unit4, unit3);

        Map<TestUnitId, Duration> known = Map.of(
                unit6.id(), Duration.ofSeconds(6),
                unit5.id(), Duration.ofSeconds(5),
                unit4.id(), Duration.ofSeconds(4),
                unit3.id(), Duration.ofSeconds(3));
        TestHistoryPort testHistoryPort = mock(TestHistoryPort.class);
        when(testHistoryPort.averageDurations(eq(PROJECT_KEY), eq(idsOf(units)))).thenReturn(known);

        HistoricalDurationStrategy strategy = new HistoricalDurationStrategy(testHistoryPort);
        List<ExecutionBatch> batches = strategy.schedule(units, 2, PROJECT_KEY);

        assertEquals(2, batches.size());
        assertPartitions(units, batches);
        for (ExecutionBatch batch : batches) {
            Duration total = batch.testUnits().stream()
                    .map(unit -> known.get(unit.id()))
                    .reduce(Duration.ZERO, Duration::plus);
            assertEquals(Duration.ofSeconds(9), total,
                    "expected batch " + batch.id() + " to carry a balanced 9s total, got " + total);
        }
    }

    @Test
    void fallsBackToTheAverageOfKnownDurationsForUnitsWithNoHistory() {
        TestUnit known6s = testUnit("t-known-6s");
        TestUnit known3s = testUnit("t-known-3s");
        TestUnit unknownA = testUnit("t-unknown-a");
        TestUnit unknownB = testUnit("t-unknown-b");
        List<TestUnit> units = List.of(known6s, known3s, unknownA, unknownB);

        // Only known6s/known3s have history; unknownA/unknownB are absent from
        // the map entirely (per TestHistoryPort's contract: no fabricated
        // defaults from the port itself). The strategy must fall back to the
        // average of what *is* known -- (6000 + 3000) / 2 = 4500ms -- for both.
        Map<TestUnitId, Duration> known = Map.of(
                known6s.id(), Duration.ofSeconds(6),
                known3s.id(), Duration.ofSeconds(3));
        TestHistoryPort testHistoryPort = mock(TestHistoryPort.class);
        when(testHistoryPort.averageDurations(eq(PROJECT_KEY), eq(idsOf(units)))).thenReturn(known);

        HistoricalDurationStrategy strategy = new HistoricalDurationStrategy(testHistoryPort);
        List<ExecutionBatch> batches = strategy.schedule(units, 2, PROJECT_KEY);

        assertEquals(2, batches.size());
        assertPartitions(units, batches);
        // Resolved durations: known6s=6000ms, unknownA=4500ms (fallback),
        // unknownB=4500ms (fallback), known3s=3000ms. Sorted descending
        // (ties keep original relative order): known6s, unknownA, unknownB,
        // known3s. Seed: batch-1=known6s(6000), batch-2=unknownA(4500).
        // unknownB(4500) goes to the then-lighter batch-2 (-> 9000);
        // known3s(3000) then goes to batch-1 (-> 9000). This is fully
        // deterministic: no two candidate totals are ever equal at the point
        // of comparison.
        ExecutionBatch batch1 = batches.get(0);
        ExecutionBatch batch2 = batches.get(1);
        assertEquals(List.of(known6s, known3s), batch1.testUnits());
        assertEquals(List.of(unknownA, unknownB), batch2.testUnits());
    }

    @Test
    void degradesToARoughlyEvenDistributionWhenNoHistoryIsKnownAtAll() {
        List<TestUnit> units = testUnits(5);
        TestHistoryPort testHistoryPort = mock(TestHistoryPort.class);
        when(testHistoryPort.averageDurations(eq(PROJECT_KEY), eq(idsOf(units)))).thenReturn(Map.of());

        HistoricalDurationStrategy strategy = new HistoricalDurationStrategy(testHistoryPort);
        List<ExecutionBatch> batches = strategy.schedule(units, 3, PROJECT_KEY);

        assertEquals(3, batches.size());
        assertPartitions(units, batches);
        for (ExecutionBatch batch : batches) {
            assertTrue(batch.size() >= 1, "every batch must be non-empty");
        }
    }

    @Test
    void looksUpHistoryUsingTheExactProjectKeyAndTestUnitIdsPassedToSchedule() {
        List<TestUnit> units = testUnits(3);
        TestHistoryPort testHistoryPort = mock(TestHistoryPort.class);
        when(testHistoryPort.averageDurations(eq(PROJECT_KEY), eq(idsOf(units)))).thenReturn(Map.of());

        HistoricalDurationStrategy strategy = new HistoricalDurationStrategy(testHistoryPort);
        strategy.schedule(units, 2, PROJECT_KEY);

        verify(testHistoryPort).averageDurations(PROJECT_KEY, idsOf(units));
    }

    @Test
    void rejectsNullTestHistoryPortAtConstruction() {
        assertThrows(NullPointerException.class, () -> new HistoricalDurationStrategy(null));
    }

    @Test
    void rejectsEmptyTestUnitList() {
        HistoricalDurationStrategy strategy = new HistoricalDurationStrategy(mock(TestHistoryPort.class));
        assertThrows(IllegalArgumentException.class, () -> strategy.schedule(List.of(), 3, PROJECT_KEY));
    }

    @Test
    void rejectsNonPositiveWorkerCount() {
        HistoricalDurationStrategy strategy = new HistoricalDurationStrategy(mock(TestHistoryPort.class));
        List<TestUnit> units = testUnits(2);
        assertThrows(IllegalArgumentException.class, () -> strategy.schedule(units, 0, PROJECT_KEY));
    }

    @Test
    void rejectsNullProjectKey() {
        HistoricalDurationStrategy strategy = new HistoricalDurationStrategy(mock(TestHistoryPort.class));
        List<TestUnit> units = testUnits(2);
        assertThrows(NullPointerException.class, () -> strategy.schedule(units, 2, null));
    }

    /** Every input unit appears in exactly one output batch, with none lost or duplicated. */
    private static void assertPartitions(List<TestUnit> originalUnits, List<ExecutionBatch> batches) {
        List<TestUnit> flattened = new ArrayList<>();
        batches.forEach(batch -> flattened.addAll(batch.testUnits()));
        assertEquals(originalUnits.size(), flattened.size());
        assertTrue(flattened.containsAll(originalUnits));
        assertTrue(originalUnits.containsAll(flattened));
    }

    private static List<TestUnitId> idsOf(List<TestUnit> units) {
        return units.stream().map(TestUnit::id).toList();
    }

    private static TestUnit testUnit(String name) {
        String className = "org.example." + name;
        return TestUnit.ofClass(new TestUnitId(className), className);
    }

    private static List<TestUnit> testUnits(int count) {
        List<TestUnit> units = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            units.add(testUnit("Test" + i));
        }
        return units;
    }
}
