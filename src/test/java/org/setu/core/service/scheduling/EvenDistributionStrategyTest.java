package org.setu.core.service.scheduling;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvenDistributionStrategyTest {

    private final EvenDistributionStrategy strategy = new EvenDistributionStrategy();

    @Test
    void splitsEvenlyWhenTestCountIsAMultipleOfWorkerCount() {
        List<TestUnit> units = testUnits(6);

        List<ExecutionBatch> batches = strategy.schedule(units, 3, "test-project");

        assertEquals(3, batches.size());
        for (ExecutionBatch batch : batches) {
            assertEquals(2, batch.size());
        }
        assertPartitions(units, batches);
    }

    @Test
    void distributesTheRemainderAcrossBatchesRatherThanOneOversizedBatch() {
        List<TestUnit> units = testUnits(5);

        List<ExecutionBatch> batches = strategy.schedule(units, 2, "test-project");

        assertEquals(2, batches.size());
        List<Integer> sizes = batches.stream().map(ExecutionBatch::size).sorted().toList();
        // 5 units over 2 batches: sizes must differ by at most one (2 and 3), never (1 and 4).
        assertEquals(List.of(2, 3), sizes);
        assertPartitions(units, batches);
    }

    @Test
    void capsBatchCountAtTheNumberOfTestUnitsWhenWorkersOutnumberTests() {
        List<TestUnit> units = testUnits(3);

        List<ExecutionBatch> batches = strategy.schedule(units, 10, "test-project");

        assertEquals(3, batches.size());
        for (ExecutionBatch batch : batches) {
            assertEquals(1, batch.size());
        }
        assertPartitions(units, batches);
    }

    @Test
    void rejectsEmptyTestUnitList() {
        assertThrows(IllegalArgumentException.class, () -> strategy.schedule(List.of(), 3, "test-project"));
    }

    @Test
    void rejectsNonPositiveWorkerCount() {
        List<TestUnit> units = testUnits(2);
        assertThrows(IllegalArgumentException.class, () -> strategy.schedule(units, 0, "test-project"));
    }

    @Test
    void rejectsNullProjectKey() {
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

    private static List<TestUnit> testUnits(int count) {
        List<TestUnit> units = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String className = "org.example.Test" + i;
            units.add(TestUnit.ofClass(new TestUnitId(className), className));
        }
        return units;
    }
}
