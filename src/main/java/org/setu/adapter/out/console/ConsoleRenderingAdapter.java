package org.setu.adapter.out.console;

import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.ports.out.ReportingPort;

import java.io.PrintStream;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The sole owner of console output for the application, per CLAUDE.md's rule
 * that "only the renderer owns console output."
 *
 * <p>Translates the plain {@link WorkerEvent} stream and the final
 * {@link ExecutionSummary} into human-readable, timestamped, worker-attributed
 * lines (per the project's logging philosophy), and streams them live as they
 * arrive rather than buffering until the end.
 *
 * <p>Informational events are written to the injected "out" stream;
 * {@link WorkerEvent.Failure} (a worker-level crash, as opposed to an
 * individual failing test) is written to the injected "err" stream instead,
 * so that infrastructure-level failures are visually distinguishable from
 * ordinary progress and test outcomes.
 *
 * <p><b>Thread-safety:</b> {@link ReportingPort#onWorkerEvent} may be invoked
 * concurrently by multiple worker threads at once (see that method's
 * contract). Each event is rendered into a single, complete {@link String}
 * first, and only then written with one {@code println} call while holding
 * an internal lock, so that no two threads can ever interleave partial lines
 * or corrupt each other's output. The same lock guards {@link #onExecutionSummary}
 * so the final summary can never be interleaved with a straggling event line.
 *
 * <p><b>Per-worker color.</b> When color is enabled, every line attributed to
 * a given {@link WorkerId} — on either stream — is wrapped in the same ANSI
 * color for that worker's entire lifetime, so a busy multi-worker run reads
 * as clearly separated per-worker streams rather than one interleaved wall of
 * text. Colors are assigned the first time each worker id is seen, round-robin
 * from a fixed palette shuffled once per adapter instance (so which color a
 * given worker gets varies run to run, without ever handing two co-running
 * workers in the same run the same color unless there are more workers than
 * palette entries). The final {@link #onExecutionSummary} block is never
 * colored, since it is not attributed to any single worker.
 */
public final class ConsoleRenderingAdapter implements ReportingPort {

    private static final DateTimeFormatter TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    /**
     * ANSI foreground colors used to distinguish workers. Deliberately
     * excludes red: individual test outcomes already use the literal words
     * "PASSED"/"FAILED" to signal success/failure, and coloring an otherwise
     * unremarkable worker's lines red would visually suggest a failure that
     * may not exist.
     */
    private static final List<String> WORKER_COLOR_PALETTE = List.of(
            "[35m", // magenta (purple)
            "[34m", // blue
            "[32m", // green
            "[33m", // yellow
            "[36m", // cyan
            "[95m", // bright magenta
            "[94m", // bright blue
            "[92m", // bright green
            "[93m", // bright yellow
            "[96m"  // bright cyan
    );

    private static final String COLOR_RESET = "[0m";

    /**
     * Guards every write to {@link #out} and {@link #err} so that lines
     * emitted by concurrently-running workers are never interleaved.
     */
    private final Object lock = new Object();

    private final PrintStream out;
    private final PrintStream err;
    private final boolean colorEnabled;
    private final List<String> shuffledPalette;
    private final Map<WorkerId, String> workerColors = new ConcurrentHashMap<>();
    private final AtomicInteger nextPaletteIndex = new AtomicInteger();

    /**
     * Creates an adapter that writes to the real process streams, with color
     * enabled unless the user has opted out per the
     * <a href="https://no-color.org/">NO_COLOR</a> convention (the
     * {@code NO_COLOR} environment variable is set, to any value).
     */
    public ConsoleRenderingAdapter() {
        this(System.out, System.err, System.getenv("NO_COLOR") == null);
    }

    /**
     * Creates an adapter that writes to the given streams with color
     * disabled, allowing tests to inject an in-memory stream and assert on
     * plain rendered content instead of capturing real stdout/stderr.
     *
     * @param out stream for informational progress/result output
     * @param err stream for worker-level failure output
     */
    public ConsoleRenderingAdapter(PrintStream out, PrintStream err) {
        this(out, err, false);
    }

    /**
     * Creates an adapter with full control over color output.
     *
     * @param out          stream for informational progress/result output
     * @param err          stream for worker-level failure output
     * @param colorEnabled whether to wrap each worker's lines in that
     *                     worker's assigned ANSI color; {@code false} renders
     *                     plain text exactly as before per-worker coloring
     *                     existed
     */
    public ConsoleRenderingAdapter(PrintStream out, PrintStream err, boolean colorEnabled) {
        this.out = Objects.requireNonNull(out, "out must not be null");
        this.err = Objects.requireNonNull(err, "err must not be null");
        this.colorEnabled = colorEnabled;
        List<String> shuffled = new ArrayList<>(WORKER_COLOR_PALETTE);
        Collections.shuffle(shuffled);
        this.shuffledPalette = List.copyOf(shuffled);
    }

    /**
     * Renders a single worker event as one timestamped, worker-attributed
     * line and writes it atomically to the appropriate stream.
     *
     * @param event the worker event to report
     */
    @Override
    public void onWorkerEvent(WorkerEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        PrintStream target = event instanceof WorkerEvent.Failure ? err : out;
        String rendered = render(event);
        synchronized (lock) {
            target.println(rendered);
        }
    }

    /**
     * Renders the final aggregated outcome as a concise multi-line summary:
     * an "aggregating" banner, whether coverage was merged, total duration,
     * pass/fail/skip counts, and an overall verdict.
     *
     * @param summary the final execution summary
     */
    @Override
    public void onExecutionSummary(ExecutionSummary summary) {
        Objects.requireNonNull(summary, "summary must not be null");
        StringBuilder text = new StringBuilder();
        text.append(System.lineSeparator());
        text.append("Aggregating reports...").append(System.lineSeparator());
        if (!summary.coverageReports().isEmpty()) {
            text.append("Coverage merged.").append(System.lineSeparator());
        }
        text.append(String.format("%d passed, %d failed, %d skipped (%d total)",
                summary.passedCount(), summary.failedCount(), summary.skippedCount(), summary.totalTests()));
        text.append(System.lineSeparator());
        if (!summary.crashedWorkers().isEmpty()) {
            text.append(summary.crashedWorkers().size()).append(" worker(s) crashed.").append(System.lineSeparator());
        }
        text.append("Finished in ").append(formatDuration(summary.totalDuration())).append(".").append(System.lineSeparator());
        text.append(summary.isSuccessful() ? "BUILD SUCCESSFUL" : "BUILD FAILED");
        String rendered = text.toString();
        synchronized (lock) {
            out.println(rendered);
        }
    }

    /**
     * Renders any {@link WorkerEvent} variant into its single-line
     * presentation, exhaustively over the sealed interface so a future
     * variant fails to compile here until handled.
     */
    private String render(WorkerEvent event) {
        return switch (event) {
            case WorkerEvent.Started started ->
                    line(started.timestamp(), started.workerId(), "Started batch " + started.batchId());
            case WorkerEvent.Progress progress ->
                    line(progress.timestamp(), progress.workerId(), String.format(
                            "Progress: %d/%d tests completed", progress.completedTests(), progress.totalTests()));
            case WorkerEvent.LogOutput logOutput ->
                    line(logOutput.timestamp(), logOutput.workerId(), logOutput.line());
            case WorkerEvent.TestCompleted testCompleted ->
                    line(testCompleted.timestamp(), testCompleted.workerId(), renderTestResult(testCompleted.result()));
            case WorkerEvent.Failure failure ->
                    line(failure.timestamp(), failure.workerId(), "FAILED: " + renderFailureDetail(failure.detail()));
            case WorkerEvent.CoverageGenerated coverageGenerated ->
                    line(coverageGenerated.timestamp(), coverageGenerated.workerId(), String.format(
                            "Coverage generated (%s) at %s",
                            coverageGenerated.report().format(), coverageGenerated.report().location()));
            case WorkerEvent.Finished finished ->
                    line(finished.timestamp(), finished.workerId(), renderWorkerResult(finished.result()));
        };
    }

    /**
     * Renders the outcome of a single completed test.
     */
    private static String renderTestResult(TestResult result) {
        String verdict = switch (result.outcome()) {
            case PASSED -> "PASSED";
            case FAILED -> "FAILED";
            case SKIPPED -> "SKIPPED";
        };
        String suffix = result.failureDetail().map(detail -> " - " + renderFailureDetail(detail)).orElse("");
        return result.testUnitId() + " " + verdict + suffix;
    }

    /**
     * Renders a worker's final result: either the pass/fail/skip tally for a
     * worker that ran to completion, or a crash notice for one that did not.
     */
    private static String renderWorkerResult(WorkerResult result) {
        String duration = formatDuration(result.duration());
        if (result.isCrashed()) {
            // WorkerResult.crashed(...) requires a non-null failure, so this is
            // always present whenever isCrashed() is true; orElseThrow makes
            // that invariant explicit rather than silently masking a violation.
            String reason = result.workerFailureDetail()
                    .map(ConsoleRenderingAdapter::renderFailureDetail)
                    .orElseThrow(() -> new IllegalStateException("crashed WorkerResult without a failure detail"));
            return "CRASHED after " + duration + ": " + reason;
        }
        return String.format("%d passed, %d failed, %d skipped in %s",
                result.passedCount(), result.failedCount(), result.skippedCount(), duration);
    }

    /**
     * Renders a {@link FailureDetail} as a single-line description, omitting
     * the stack trace (which is preserved in the underlying report, not the
     * live console stream) to keep progress output readable.
     */
    private static String renderFailureDetail(FailureDetail detail) {
        return detail.type() != null ? detail.type() + ": " + detail.message() : detail.message();
    }

    /**
     * Prefixes a message with its timestamp and worker id, per the project's
     * logging philosophy that every log line be both timestamped and
     * attributed to a worker, then wraps the whole line in that worker's
     * assigned color if {@link #colorEnabled}.
     */
    private String line(Instant timestamp, WorkerId workerId, String message) {
        String content = "[" + TIMESTAMP_FORMAT.format(timestamp) + "] [" + workerId + "] " + message;
        return colorEnabled ? colorFor(workerId) + content + COLOR_RESET : content;
    }

    /**
     * Returns the ANSI color code assigned to {@code workerId}, assigning one
     * the first time this worker is seen. Assignment is round-robin over
     * {@link #shuffledPalette} via {@link #nextPaletteIndex}, wrapping around
     * (reusing colors) once there are more distinct workers than palette
     * entries. {@link Map#computeIfAbsent} guarantees the palette index is
     * only ever consumed once per worker even under concurrent calls for the
     * same new worker id.
     */
    private String colorFor(WorkerId workerId) {
        return workerColors.computeIfAbsent(workerId,
                id -> shuffledPalette.get(nextPaletteIndex.getAndIncrement() % shuffledPalette.size()));
    }

    /**
     * Formats a duration the way CLAUDE.md's example output does (e.g.
     * {@code "6m 12s"}), omitting leading zero-valued units and falling back
     * to milliseconds for sub-second durations.
     */
    private static String formatDuration(Duration duration) {
        long totalSeconds = duration.toSeconds();
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format("%dh %dm %ds", hours, minutes, seconds);
        }
        if (minutes > 0) {
            return String.format("%dm %ds", minutes, seconds);
        }
        if (seconds > 0) {
            return String.format("%ds", seconds);
        }
        return duration.toMillis() + "ms";
    }
}
