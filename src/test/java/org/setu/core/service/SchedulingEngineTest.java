package org.setu.core.service;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;
import org.setu.core.service.scheduling.SchedulingStrategy;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SchedulingEngineTest {

    @Test
    void delegatesBatchCompositionEntirelyToTheConfiguredStrategy() {
        TestUnit unit = TestUnit.ofClass(new TestUnitId("org.example.ATest"), "org.example.ATest");
        List<TestUnit> units = List.of(unit);
        ExecutionBatch expectedBatch = new ExecutionBatch(new BatchId("batch-1"), units);

        RecordingStrategy strategy = new RecordingStrategy(List.of(expectedBatch));
        SchedulingEngine engine = new SchedulingEngine(strategy);

        List<ExecutionBatch> batches = engine.createBatches(units, 4, "test-project");

        assertSame(units, strategy.receivedTestUnits);
        assertEquals(4, strategy.receivedWorkerCount);
        assertEquals("test-project", strategy.receivedProjectKey);
        assertEquals(List.of(expectedBatch), batches);
    }

    @Test
    void rejectsEmptyTestUnitListBeforeConsultingTheStrategy() {
        RecordingStrategy strategy = new RecordingStrategy(List.of());
        SchedulingEngine engine = new SchedulingEngine(strategy);

        assertThrows(IllegalArgumentException.class, () -> engine.createBatches(List.of(), 4, "test-project"));
        assertEquals(0, strategy.invocationCount);
    }

    @Test
    void rejectsNonPositiveMaxWorkersBeforeConsultingTheStrategy() {
        TestUnit unit = TestUnit.ofClass(new TestUnitId("org.example.ATest"), "org.example.ATest");
        RecordingStrategy strategy = new RecordingStrategy(List.of());
        SchedulingEngine engine = new SchedulingEngine(strategy);

        assertThrows(IllegalArgumentException.class, () -> engine.createBatches(List.of(unit), 0, "test-project"));
        assertEquals(0, strategy.invocationCount);
    }

    @Test
    void rejectsNullProjectKeyBeforeConsultingTheStrategy() {
        TestUnit unit = TestUnit.ofClass(new TestUnitId("org.example.ATest"), "org.example.ATest");
        RecordingStrategy strategy = new RecordingStrategy(List.of());
        SchedulingEngine engine = new SchedulingEngine(strategy);

        assertThrows(NullPointerException.class, () -> engine.createBatches(List.of(unit), 4, null));
        assertEquals(0, strategy.invocationCount);
    }

    @Test
    void rejectsNullStrategyAtConstruction() {
        assertThrows(NullPointerException.class, () -> new SchedulingEngine(null));
    }

    private static final class RecordingStrategy implements SchedulingStrategy {
        private final List<ExecutionBatch> toReturn;
        private List<TestUnit> receivedTestUnits;
        private int receivedWorkerCount;
        private String receivedProjectKey;
        private int invocationCount;

        private RecordingStrategy(List<ExecutionBatch> toReturn) {
            this.toReturn = toReturn;
        }

        @Override
        public List<ExecutionBatch> schedule(List<TestUnit> testUnits, int workerCount, String projectKey) {
            invocationCount++;
            receivedTestUnits = testUnits;
            receivedWorkerCount = workerCount;
            receivedProjectKey = projectKey;
            return toReturn;
        }
    }
}
