package org.setu.adapter.out.docker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.setu.core.domain.TestOutcome;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SurefireReportReaderTest {

    /**
     * Stands in for a worker's per-worker host temp directory (bind-mounted
     * over the container's {@code target/} directory) — a plain "reports
     * root", not a fake project root with its own {@code target/}
     * subdirectory, matching {@link SurefireReportReader#read}'s contract.
     */
    @TempDir
    Path workerTargetDir;

    @Test
    void readsPassedFailedAndSkippedTestcasesFromAReport() throws IOException {
        writeReport("com.example.MixedTest", """
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuite name="com.example.MixedTest" tests="3" failures="1" errors="0" skipped="1" time="0.06">
                    <testcase name="passes" classname="com.example.MixedTest" time="0.02"/>
                    <testcase name="fails" classname="com.example.MixedTest" time="0.03">
                        <failure message="expected: &lt;1&gt; but was: &lt;2&gt;" type="org.opentest4j.AssertionFailedError">org.opentest4j.AssertionFailedError: expected: &lt;1&gt; but was: &lt;2&gt;
                    at com.example.MixedTest.fails(MixedTest.java:10)
                </failure>
                    </testcase>
                    <testcase name="skips" classname="com.example.MixedTest" time="0.0">
                        <skipped/>
                    </testcase>
                </testsuite>
                """);

        List<TestResult> results = SurefireReportReader.read(workerTargetDir, "com.example.MixedTest").orElseThrow();

        assertEquals(3, results.size());
        TestResult passed = findByMethod(results, "passes");
        assertEquals(TestOutcome.PASSED, passed.outcome());
        assertEquals(Duration.ofMillis(20), passed.duration());

        TestResult failed = findByMethod(results, "fails");
        assertEquals(TestOutcome.FAILED, failed.outcome());
        assertEquals("org.opentest4j.AssertionFailedError", failed.failureDetail().orElseThrow().type());
        assertTrue(failed.failureDetail().orElseThrow().message().contains("expected: <1> but was: <2>"));

        TestResult skipped = findByMethod(results, "skips");
        assertEquals(TestOutcome.SKIPPED, skipped.outcome());
    }

    @Test
    void mintsTestUnitIdsInTheClassHashMethodConventionMatchingTestUnitQualifiedName() throws IOException {
        writeReport("com.example.IdTest", """
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuite name="com.example.IdTest" tests="1" failures="0" errors="0" skipped="0" time="0.01">
                    <testcase name="checksId" classname="com.example.IdTest" time="0.01"/>
                </testsuite>
                """);

        List<TestResult> results = SurefireReportReader.read(workerTargetDir, "com.example.IdTest").orElseThrow();

        assertEquals(new TestUnitId("com.example.IdTest#checksId"), results.get(0).testUnitId());
    }

    @Test
    void treatsAnErrorElementTheSameAsAFailure() throws IOException {
        writeReport("com.example.ErrorTest", """
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuite name="com.example.ErrorTest" tests="1" failures="0" errors="1" skipped="0" time="0.01">
                    <testcase name="throws" classname="com.example.ErrorTest" time="0.01">
                        <error message="boom" type="java.lang.IllegalStateException">java.lang.IllegalStateException: boom</error>
                    </testcase>
                </testsuite>
                """);

        List<TestResult> results = SurefireReportReader.read(workerTargetDir, "com.example.ErrorTest").orElseThrow();

        assertEquals(TestOutcome.FAILED, results.get(0).outcome());
        assertEquals("java.lang.IllegalStateException", results.get(0).failureDetail().orElseThrow().type());
    }

    @Test
    void returnsEmptyWhenNoReportExistsForTheClass() {
        Optional<List<TestResult>> result = SurefireReportReader.read(workerTargetDir, "com.example.NeverRan");

        assertTrue(result.isEmpty());
    }

    @Test
    void returnsEmptyForAMalformedReportInsteadOfThrowing() throws IOException {
        Path reportDir = workerTargetDir.resolve("surefire-reports");
        Files.createDirectories(reportDir);
        Files.writeString(reportDir.resolve("TEST-com.example.Broken.xml"), "<testsuite><not-closed>");

        Optional<List<TestResult>> result = SurefireReportReader.read(workerTargetDir, "com.example.Broken");

        assertFalse(result.isPresent());
    }

    private void writeReport(String className, String xml) throws IOException {
        Path reportDir = workerTargetDir.resolve("surefire-reports");
        Files.createDirectories(reportDir);
        Files.writeString(reportDir.resolve("TEST-" + className + ".xml"), xml);
    }

    private static TestResult findByMethod(List<TestResult> results, String methodName) {
        return results.stream()
                .filter(result -> result.testUnitId().value().endsWith("#" + methodName))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no result for method " + methodName));
    }
}
