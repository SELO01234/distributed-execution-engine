package org.setu.core.service.history;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.TestOutcome;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClassLevelTestResultAggregatorTest {

    @Test
    void collapsesMultiplePassedMethodResultsInOneClassIntoOnePassedResult() {
        TestResult methodOne = TestResult.passed(new TestUnitId("org.example.ATest#methodOne"), Duration.ofMillis(10));
        TestResult methodTwo = TestResult.passed(new TestUnitId("org.example.ATest#methodTwo"), Duration.ofMillis(20));

        List<TestResult> aggregated = ClassLevelTestResultAggregator.aggregate(List.of(methodOne, methodTwo));

        assertEquals(1, aggregated.size());
        TestResult result = aggregated.get(0);
        assertEquals(new TestUnitId("org.example.ATest"), result.testUnitId());
        assertEquals(TestOutcome.PASSED, result.outcome());
        assertEquals(Duration.ofMillis(30), result.duration());
    }

    @Test
    void groupsMultipleClassesIndependentlyInFirstSeenOrder() {
        TestResult bMethod = TestResult.passed(new TestUnitId("org.example.BTest#methodOne"), Duration.ofMillis(5));
        TestResult aMethodOne = TestResult.passed(new TestUnitId("org.example.ATest#methodOne"), Duration.ofMillis(1));
        TestResult aMethodTwo = TestResult.passed(new TestUnitId("org.example.ATest#methodTwo"), Duration.ofMillis(2));

        List<TestResult> aggregated =
                ClassLevelTestResultAggregator.aggregate(List.of(bMethod, aMethodOne, aMethodTwo));

        assertEquals(2, aggregated.size());
        assertEquals(new TestUnitId("org.example.BTest"), aggregated.get(0).testUnitId());
        assertEquals(Duration.ofMillis(5), aggregated.get(0).duration());
        assertEquals(new TestUnitId("org.example.ATest"), aggregated.get(1).testUnitId());
        assertEquals(Duration.ofMillis(3), aggregated.get(1).duration());
    }

    @Test
    void oneFailingMethodMakesTheWholeClassResultFailedWithSummedDuration() {
        TestResult passing = TestResult.passed(new TestUnitId("org.example.ATest#methodOne"), Duration.ofMillis(10));
        FailureDetail failureDetail = new FailureDetail("java.lang.AssertionError", "boom", null);
        TestResult failing = TestResult.failed(new TestUnitId("org.example.ATest#methodTwo"), Duration.ofMillis(15), failureDetail);

        List<TestResult> aggregated = ClassLevelTestResultAggregator.aggregate(List.of(passing, failing));

        assertEquals(1, aggregated.size());
        TestResult result = aggregated.get(0);
        assertEquals(TestOutcome.FAILED, result.outcome());
        assertEquals(Duration.ofMillis(25), result.duration());
        assertEquals(failureDetail, result.failure());
    }

    @Test
    void twoFailingMethodsUseTheFirstFailureDetailInInputOrder() {
        FailureDetail firstFailureDetail = new FailureDetail("java.lang.AssertionError", "first failure", null);
        FailureDetail secondFailureDetail = new FailureDetail("java.lang.RuntimeException", "second failure", null);
        TestResult firstFailing =
                TestResult.failed(new TestUnitId("org.example.ATest#methodOne"), Duration.ofMillis(1), firstFailureDetail);
        TestResult secondFailing =
                TestResult.failed(new TestUnitId("org.example.ATest#methodTwo"), Duration.ofMillis(2), secondFailureDetail);

        List<TestResult> aggregated = ClassLevelTestResultAggregator.aggregate(List.of(firstFailing, secondFailing));

        assertEquals(1, aggregated.size());
        assertEquals(firstFailureDetail, aggregated.get(0).failure());
    }

    @Test
    void allSkippedMethodsProduceASkippedResultWithZeroDuration() {
        TestResult skippedOne = TestResult.skipped(new TestUnitId("org.example.ATest#methodOne"));
        TestResult skippedTwo = TestResult.skipped(new TestUnitId("org.example.ATest#methodTwo"));

        List<TestResult> aggregated = ClassLevelTestResultAggregator.aggregate(List.of(skippedOne, skippedTwo));

        assertEquals(1, aggregated.size());
        TestResult result = aggregated.get(0);
        assertEquals(TestOutcome.SKIPPED, result.outcome());
        assertEquals(Duration.ZERO, result.duration());
    }

    @Test
    void aMixOfPassedAndSkippedWithNoFailuresIsReportedAsPassed() {
        TestResult passing = TestResult.passed(new TestUnitId("org.example.ATest#methodOne"), Duration.ofMillis(7));
        TestResult skipped = TestResult.skipped(new TestUnitId("org.example.ATest#methodTwo"));

        List<TestResult> aggregated = ClassLevelTestResultAggregator.aggregate(List.of(passing, skipped));

        assertEquals(1, aggregated.size());
        TestResult result = aggregated.get(0);
        assertEquals(TestOutcome.PASSED, result.outcome());
        assertEquals(Duration.ofMillis(7), result.duration());
    }

    @Test
    void aClassLevelIdWithNoMethodSuffixFormsItsOwnGroupOfOneUnchanged() {
        TestResult crashFallback = TestResult.failed(
                new TestUnitId("org.example.ATest"), Duration.ofMillis(3),
                new FailureDetail(null, "worker crashed before a report was produced", null));

        List<TestResult> aggregated = ClassLevelTestResultAggregator.aggregate(List.of(crashFallback));

        assertEquals(1, aggregated.size());
        assertEquals(new TestUnitId("org.example.ATest"), aggregated.get(0).testUnitId());
        assertEquals(TestOutcome.FAILED, aggregated.get(0).outcome());
        assertEquals(Duration.ofMillis(3), aggregated.get(0).duration());
    }

    @Test
    void emptyInputReturnsEmptyListWithoutThrowing() {
        List<TestResult> aggregated = ClassLevelTestResultAggregator.aggregate(List.of());

        assertTrue(aggregated.isEmpty());
    }
}
