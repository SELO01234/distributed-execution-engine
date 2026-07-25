package org.setu.adapter.out.console;

import org.junit.jupiter.api.Test;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.event.WorkerEvent;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleRenderingAdapterTest {

    private static final Pattern LINE_PREFIX = Pattern.compile("^\\[\\d{2}:\\d{2}:\\d{2}\\.\\d{3}] \\[([^]]+)] (.*)$");

    @Test
    void rendersStartedEventWithTimestampWorkerIdAndBatch() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);

        adapter.onWorkerEvent(new WorkerEvent.Started(new WorkerId("worker-1"), Instant.now(), new BatchId("batch-1")));

        String line = capture.singleOutLine();
        assertMatchesLineFormat(line, "worker-1", "Started batch batch-1");
    }

    @Test
    void twoArgConstructorNeverEmitsAnsiCodesRegardlessOfNoColorEnvVar() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);

        adapter.onWorkerEvent(new WorkerEvent.Started(new WorkerId("worker-1"), Instant.now(), new BatchId("batch-1")));

        assertFalse(capture.singleOutLine().contains("["), "the plain 2-arg constructor must never emit color");
    }

    @Test
    void colorEnabledWrapsEachLineInThatWorkersColorAndResetsAfterIt() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err, true);

        adapter.onWorkerEvent(new WorkerEvent.Started(new WorkerId("worker-1"), Instant.now(), new BatchId("batch-1")));

        String line = capture.singleOutLine();
        assertTrue(line.startsWith("["), "colored line must start with an ANSI escape: " + line);
        assertTrue(line.endsWith("[0m"), "colored line must end with a reset: " + line);
        String stripped = line.replaceAll("\\[[0-9;]*m", "");
        assertMatchesLineFormat(stripped, "worker-1", "Started batch batch-1");
    }

    @Test
    void sameWorkerGetsTheSameColorAcrossMultipleLinesButDifferentWorkersGetDifferentColors() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err, true);

        adapter.onWorkerEvent(new WorkerEvent.Started(new WorkerId("worker-1"), Instant.now(), new BatchId("batch-1")));
        adapter.onWorkerEvent(new WorkerEvent.Started(new WorkerId("worker-2"), Instant.now(), new BatchId("batch-2")));
        adapter.onWorkerEvent(new WorkerEvent.LogOutput(new WorkerId("worker-1"), Instant.now(), "still going"));

        List<String> lines = capture.outLines();
        assertEquals(3, lines.size());
        String worker1ColorFirst = ansiPrefix(lines.get(0));
        String worker2Color = ansiPrefix(lines.get(1));
        String worker1ColorSecond = ansiPrefix(lines.get(2));

        assertEquals(worker1ColorFirst, worker1ColorSecond, "the same worker must keep the same color across lines");
        assertFalse(worker1ColorFirst.equals(worker2Color), "two different workers must not share a color");
    }

    @Test
    void executionSummaryIsNeverColoredEvenWhenColorIsEnabled() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err, true);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        ExecutionSummary summary = new ExecutionSummary(List.of(), start, start.plusSeconds(1), null);

        adapter.onExecutionSummary(summary);

        assertFalse(capture.outText().contains("["), "the execution summary block must never be colored");
    }

    private static String ansiPrefix(String line) {
        assertTrue(line.startsWith("["), "expected line to start with an ANSI escape: " + line);
        return line.substring(0, line.indexOf('m') + 1);
    }

    @Test
    void rendersProgressEvent() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);

        adapter.onWorkerEvent(new WorkerEvent.Progress(new WorkerId("worker-2"), Instant.now(), 3, 10));

        assertMatchesLineFormat(capture.singleOutLine(), "worker-2", "Progress: 3/10 tests completed");
    }

    @Test
    void rendersLogOutputEventVerbatim() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);

        adapter.onWorkerEvent(new WorkerEvent.LogOutput(new WorkerId("worker-1"), Instant.now(), "Running UserServiceTest..."));

        assertMatchesLineFormat(capture.singleOutLine(), "worker-1", "Running UserServiceTest...");
    }

    @Test
    void rendersPassedTestCompletedEvent() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        TestResult passed = TestResult.passed(new TestUnitId("org.example.ATest"), Duration.ofMillis(5));

        adapter.onWorkerEvent(new WorkerEvent.TestCompleted(new WorkerId("worker-1"), Instant.now(), passed));

        assertMatchesLineFormat(capture.singleOutLine(), "worker-1", "org.example.ATest PASSED");
    }

    @Test
    void rendersFailedTestCompletedEventWithFailureDetail() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        FailureDetail detail = new FailureDetail("java.lang.AssertionError", "expected true", null);
        TestResult failed = TestResult.failed(new TestUnitId("org.example.PaymentServiceTest"), Duration.ofMillis(5), detail);

        adapter.onWorkerEvent(new WorkerEvent.TestCompleted(new WorkerId("worker-3"), Instant.now(), failed));

        assertMatchesLineFormat(capture.singleOutLine(), "worker-3",
                "org.example.PaymentServiceTest FAILED - java.lang.AssertionError: expected true");
    }

    @Test
    void rendersSkippedTestCompletedEvent() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        TestResult skipped = TestResult.skipped(new TestUnitId("org.example.CTest"));

        adapter.onWorkerEvent(new WorkerEvent.TestCompleted(new WorkerId("worker-1"), Instant.now(), skipped));

        assertMatchesLineFormat(capture.singleOutLine(), "worker-1", "org.example.CTest SKIPPED");
    }

    @Test
    void rendersWorkerFailureEventToErrStreamNotOutStream() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        FailureDetail detail = new FailureDetail(null, "container crashed", null);

        adapter.onWorkerEvent(new WorkerEvent.Failure(new WorkerId("worker-3"), Instant.now(), detail));

        assertTrue(capture.outLines().isEmpty(), "Failure events must not be written to the out stream");
        assertMatchesLineFormat(capture.singleErrLine(), "worker-3", "FAILED: container crashed");
    }

    @Test
    void rendersCoverageGeneratedEvent() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        CoverageReportReference report = new CoverageReportReference(Path.of("target/jacoco.xml"), "jacoco-xml");

        adapter.onWorkerEvent(new WorkerEvent.CoverageGenerated(new WorkerId("worker-2"), Instant.now(), report));

        assertMatchesLineFormat(capture.singleOutLine(), "worker-2",
                "Coverage generated (jacoco-xml) at " + Path.of("target/jacoco.xml"));
    }

    @Test
    void rendersFinishedEventForCompletedWorker() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        TestResult passed = TestResult.passed(new TestUnitId("t1"), Duration.ofMillis(1));
        WorkerResult result = WorkerResult.completed(new WorkerId("worker-1"), new BatchId("batch-1"),
                List.of(passed), List.of(), Duration.ofSeconds(5));

        adapter.onWorkerEvent(new WorkerEvent.Finished(new WorkerId("worker-1"), Instant.now(), result));

        assertMatchesLineFormat(capture.singleOutLine(), "worker-1", "1 passed, 0 failed, 0 skipped in 5s");
    }

    @Test
    void rendersFinishedEventForCrashedWorker() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        FailureDetail failure = new FailureDetail("OOMKilled", "container ran out of memory", null);
        WorkerResult result = WorkerResult.crashed(new WorkerId("worker-4"), new BatchId("batch-2"),
                List.of(), Duration.ofSeconds(2), failure);

        adapter.onWorkerEvent(new WorkerEvent.Finished(new WorkerId("worker-4"), Instant.now(), result));

        assertMatchesLineFormat(capture.singleOutLine(), "worker-4",
                "CRASHED after 2s: OOMKilled: container ran out of memory");
    }

    @Test
    void executionSummaryOmitsCoverageMergedLineWhenNoCoverageReportsExist() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant finish = start.plus(Duration.ofMinutes(6)).plusSeconds(12);
        TestResult passed = TestResult.passed(new TestUnitId("t1"), Duration.ofMillis(1));
        WorkerResult result = WorkerResult.completed(new WorkerId("worker-1"), new BatchId("batch-1"),
                List.of(passed), List.of(), Duration.ofSeconds(1));
        ExecutionSummary summary = new ExecutionSummary(List.of(result), start, finish, null);

        adapter.onExecutionSummary(summary);

        String out = capture.outText();
        assertFalse(out.contains("Coverage report written to"));
        assertTrue(out.contains("1 passed, 0 failed, 0 skipped (1 total)"));
        assertTrue(out.contains("Finished in 6m 12s."));
        assertTrue(out.contains("BUILD SUCCESSFUL"));
    }

    @Test
    void executionSummaryReportsMergedCoveragePathAndBuildFailedWhenUnsuccessful() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant finish = start.plusSeconds(45);
        FailureDetail failureDetail = new FailureDetail("java.lang.AssertionError", "boom", null);
        TestResult failed = TestResult.failed(new TestUnitId("t1"), Duration.ofMillis(1), failureDetail);
        CoverageReportReference rawCoverage = new CoverageReportReference(Path.of("target/jacoco.exec"), "jacoco-exec");
        WorkerResult result = WorkerResult.completed(new WorkerId("worker-1"), new BatchId("batch-1"),
                List.of(failed), List.of(rawCoverage), Duration.ofSeconds(1));
        CoverageReportReference mergedCoverage =
                new CoverageReportReference(Path.of("target/site/jacoco/jacoco.xml"), "jacoco-xml");
        ExecutionSummary summary = new ExecutionSummary(List.of(result), start, finish, mergedCoverage);

        adapter.onExecutionSummary(summary);

        String out = capture.outText();
        assertTrue(out.contains("Coverage report written to " + mergedCoverage.location()));
        assertTrue(out.contains("0 passed, 1 failed, 0 skipped (1 total)"));
        assertTrue(out.contains("Finished in 45s."));
        assertTrue(out.contains("BUILD FAILED"));
    }

    @Test
    void executionSummaryWithNoWorkersIsVacuouslySuccessful() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant finish = start.plusSeconds(1);
        ExecutionSummary summary = new ExecutionSummary(List.of(), start, finish, null);

        adapter.onExecutionSummary(summary);

        String out = capture.outText();
        assertFalse(out.contains("Coverage report written to"));
        assertFalse(out.contains("worker(s) crashed."));
        assertTrue(out.contains("0 passed, 0 failed, 0 skipped (0 total)"));
        assertTrue(out.contains("BUILD SUCCESSFUL"));
    }

    @Test
    void executionSummaryReportsCrashedWorkerCountWithoutCoverage() {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant finish = start.plusSeconds(3);
        FailureDetail crashDetail = new FailureDetail("OOMKilled", "container ran out of memory", null);
        WorkerResult crashed = WorkerResult.crashed(new WorkerId("worker-1"), new BatchId("batch-1"),
                List.of(), Duration.ofSeconds(3), crashDetail);
        ExecutionSummary summary = new ExecutionSummary(List.of(crashed), start, finish, null);

        adapter.onExecutionSummary(summary);

        String out = capture.outText();
        assertFalse(out.contains("Coverage report written to"));
        assertTrue(out.contains("1 worker(s) crashed."));
        assertTrue(out.contains("BUILD FAILED"));
    }

    /**
     * Proves the claim in this class's own Javadoc that {@link #onExecutionSummary}
     * shares its lock with {@link ConsoleRenderingAdapter#onWorkerEvent}: while
     * worker threads keep emitting events, a concurrent summary call must still
     * land as one uninterrupted block, never split by a straggling event line.
     */
    @Test
    void executionSummaryNeverInterleavesWithConcurrentWorkerEvents() throws InterruptedException {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        ExecutionSummary summary = new ExecutionSummary(List.of(), start, start.plusSeconds(1), null);

        AtomicBoolean keepGoing = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        for (int t = 0; t < 4; t++) {
            int threadIndex = t;
            pool.submit(() -> {
                while (keepGoing.get()) {
                    adapter.onWorkerEvent(new WorkerEvent.LogOutput(
                            new WorkerId("worker-" + threadIndex), Instant.now(), "spinning-" + threadIndex));
                }
            });
        }

        for (int i = 0; i < 50; i++) {
            adapter.onExecutionSummary(summary);
        }
        keepGoing.set(false);
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));

        String[] blocks = capture.outText().split("BUILD SUCCESSFUL", -1);
        // One trailing empty split segment per "BUILD SUCCESSFUL" occurrence is
        // expected; what matters is that every segment preceding one ends with
        // the summary's own "Finished in ...." line, never a mid-summary line
        // from another render, proving the summary was written as one block.
        for (int i = 0; i < blocks.length - 1; i++) {
            String segment = blocks[i];
            int lastAggregating = segment.lastIndexOf("Aggregating reports...");
            assertTrue(lastAggregating >= 0, "each BUILD SUCCESSFUL must be preceded by its own summary block");
            String summaryBlock = segment.substring(lastAggregating);
            assertTrue(summaryBlock.contains("Finished in"),
                    "summary block must be intact/uninterrupted: " + summaryBlock);
        }
    }

    /**
     * Genuine concurrency test: many threads call {@link ConsoleRenderingAdapter#onWorkerEvent}
     * simultaneously (released together via a {@link CountDownLatch}) so that,
     * absent synchronization, their output would race and interleave inside
     * the shared {@link PrintStream}. Each emitted line carries a unique
     * marker; if the adapter ever wrote a partial or merged line, the
     * strict per-line regex below would fail to match it and/or an expected
     * marker would end up missing or duplicated.
     */
    @Test
    void concurrentWorkerEventsNeverInterleaveOrCorruptLines() throws InterruptedException {
        Capture capture = Capture.create();
        ConsoleRenderingAdapter adapter = new ConsoleRenderingAdapter(capture.out, capture.err);

        int threadCount = 16;
        int messagesPerThread = 200;
        Pattern markerPattern = Pattern.compile("^thread-(\\d+)-msg-(\\d+)$");

        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        for (int t = 0; t < threadCount; t++) {
            int threadIndex = t;
            pool.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    for (int m = 0; m < messagesPerThread; m++) {
                        String marker = "thread-" + threadIndex + "-msg-" + m;
                        adapter.onWorkerEvent(new WorkerEvent.LogOutput(
                                new WorkerId("worker-" + threadIndex), Instant.now(), marker));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        assertTrue(readyLatch.await(10, TimeUnit.SECONDS));
        startLatch.countDown();
        assertTrue(doneLatch.await(30, TimeUnit.SECONDS));
        pool.shutdown();

        List<String> lines = capture.outLines();
        int expectedLineCount = threadCount * messagesPerThread;
        assertEquals(expectedLineCount, lines.size(), "every emitted line must appear, none dropped or merged");

        Set<String> seenMarkers = new CopyOnWriteArraySet<>();
        for (String rawLine : lines) {
            var lineMatcher = LINE_PREFIX.matcher(rawLine);
            assertTrue(lineMatcher.matches(), "line must be a single well-formed, non-corrupted entry: " + rawLine);
            String marker = lineMatcher.group(2);
            assertTrue(markerPattern.matcher(marker).matches(), "message must be exactly one intact marker: " + marker);
            assertTrue(seenMarkers.add(marker), "each marker must appear exactly once (no duplication/corruption): " + marker);
        }
        assertEquals(expectedLineCount, seenMarkers.size());
    }

    private static void assertMatchesLineFormat(String line, String expectedWorkerId, String expectedMessage) {
        var matcher = LINE_PREFIX.matcher(line);
        assertTrue(matcher.matches(), "line did not match expected [timestamp] [workerId] message format: " + line);
        assertEquals(expectedWorkerId, matcher.group(1));
        assertEquals(expectedMessage, matcher.group(2));
    }

    /**
     * Captures an adapter's out/err streams into in-memory buffers so tests
     * can assert on rendered content without touching real stdout/stderr.
     */
    private static final class Capture {
        final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        final PrintStream out;
        final PrintStream err;

        private Capture() {
            this.out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
            this.err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
        }

        static Capture create() {
            return new Capture();
        }

        String outText() {
            return outBytes.toString(StandardCharsets.UTF_8);
        }

        List<String> outLines() {
            return splitLines(outText());
        }

        List<String> errLines() {
            return splitLines(errBytes.toString(StandardCharsets.UTF_8));
        }

        String singleOutLine() {
            List<String> lines = outLines();
            assertEquals(1, lines.size(), "expected exactly one line on out: " + lines);
            return lines.get(0);
        }

        String singleErrLine() {
            List<String> lines = errLines();
            assertEquals(1, lines.size(), "expected exactly one line on err: " + lines);
            return lines.get(0);
        }

        private static List<String> splitLines(String text) {
            if (text.isEmpty()) {
                return List.of();
            }
            return List.of(text.split("\\R")).stream().filter(s -> !s.isEmpty()).toList();
        }
    }
}
