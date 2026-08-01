package org.setu.core.service.history;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class NoOpTestHistoryPortTest {

    private final NoOpTestHistoryPort port = new NoOpTestHistoryPort();

    @Test
    void alwaysReturnsAnEmptyMapRegardlessOfInput() {
        List<TestUnitId> ids = List.of(new TestUnitId("org.example.ATest"), new TestUnitId("org.example.BTest"));

        Map<TestUnitId, Duration> result = port.averageDurations("some-project", ids);

        assertTrue(result.isEmpty());
    }

    @Test
    void recordResultsDoesNotThrowForANonEmptyList() {
        List<TestResult> results = List.of(
                TestResult.passed(new TestUnitId("org.example.ATest"), Duration.ofMillis(5)));

        assertDoesNotThrow(() -> port.recordResults("some-project", results));
    }
}
