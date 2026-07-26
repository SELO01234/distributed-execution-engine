package org.setu.adapter.out.docker;

import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.ports.out.WorkerPort;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Assembles the {@link WorkerResult} for a worker's container once it has
 * exited, given its exit code — kept separate from {@link DockerWorkerAdapter}
 * so "how a container is run" stays separate from "how its output becomes a
 * {@code WorkerResult}", matching the split already applied to Surefire XML
 * parsing ({@link SurefireReportReader}) and image provisioning
 * ({@link DockerWorkerImageProvisioner}) in this same package.
 *
 * <p><b>Coverage artifact staging.</b> Before {@code workerTargetDir} is
 * deleted, {@link #buildResult} also delegates to {@link CoverageArtifactStaging#stage}
 * to copy this worker's raw JaCoCo {@code .exec} data (and, once per run,
 * the canonical compiled-classes directory) out to locations that survive
 * that deletion — see that class's Javadoc for why. The resulting {@link
 * CoverageReportReference} list is attached to {@link WorkerResult#coverageReports()}
 * on every path <b>reached by {@link #buildResult} itself</b>, including its
 * {@code terminationRequested} branch, since even a worker stopped early may
 * have produced partial, still-legitimate coverage data for whatever tests it
 * ran before being told to stop. This class only ever sees the path where
 * {@link DockerWorkerAdapter#runWorker} reaches its normal, no-exception
 * assembly call — a crash that escapes {@code runWorker} entirely (its own
 * outer {@code catch (Exception e)}, e.g. {@code waitContainerCmd} itself
 * throwing after the container has already exited, or {@code
 * DockerWorkerAdapter#completeHandle}'s exceptional branch for an {@code
 * Error} that escapes {@code runWorker} altogether) never reaches this class
 * at all — but that is no longer a coverage-dropping gap: both of those
 * crash paths now call {@link CoverageArtifactStaging#stage} directly
 * themselves whenever a {@code workerTargetDir} was already created, mirroring
 * this class's own {@code terminationRequested} branch, so a worker's partial
 * coverage data is staged consistently regardless of which of the three paths
 * (this class, {@code runWorker}'s catch, or {@code completeHandle}'s error
 * branch) ends up building its crashed {@link WorkerResult}.
 *
 * <p><b>Per-test result granularity.</b> {@link #buildResult} prefers each of
 * the batch's classes' real Surefire XML report (see {@link SurefireReportReader})
 * to recover the true per-method pass/fail/skip breakdown, rather than only
 * knowing whether the container's exit code was zero. A class that genuinely
 * passed is reported as passed even if another class in the same batch failed
 * and dragged the container's overall exit code non-zero — this only falls
 * back to synthesizing a single class-level {@link TestResult} (via
 * {@link #synthesizeClassLevelResult}) for a class whose report is missing
 * entirely, e.g. because a compile failure prevented Surefire from ever
 * running it. Per-test {@link TestResult#duration()} reflects Surefire's own
 * reported time for that method when a report was read; a synthesized
 * class-level result falls back to {@link Duration#ZERO}, since only the
 * whole container's run time is known in that case, not any individual
 * class's share of it.
 */
final class WorkerBatchResultAssembler {

    private WorkerBatchResultAssembler() {
    }

    /**
     * Builds the final {@link WorkerResult} for one worker's container.
     *
     * @param workerId             the worker that ran the container
     * @param batch                the batch that ran in the container
     * @param projectRoot          the root directory of the project under
     *                             test, used only to resolve the canonical
     *                             coverage classes directory that {@link
     *                             CoverageArtifactStaging#stage} stages
     *                             {@code workerTargetDir/classes} into (see
     *                             that class's Javadoc)
     * @param workerTargetDir      this worker's own per-worker host temp
     *                             directory, bind-mounted read-write over the
     *                             container's {@code target/} directory (see
     *                             {@code DockerWorkerAdapter#createContainer}),
     *                             where Surefire reports are read from — not
     *                             the project root, since {@code target/} is
     *                             no longer part of the (now read-only,
     *                             shared) project source bind mount
     * @param exitCode             the container's exit code
     * @param duration             how long the worker ran
     * @param logTail              the container's captured log tail, attached
     *                             to any class-level fallback's {@link FailureDetail}
     * @param terminationRequested whether the worker's handle had
     *                             {@code terminate()} called on it around the
     *                             time it finished — reported as a
     *                             {@link WorkerResult#crashed} worker crash,
     *                             not as every test having failed, per
     *                             {@link org.setu.core.domain.event.WorkerEvent.Failure}'s
     *                             documented "crashes or is killed" case
     * @param listener             notified of a {@link
     *                             org.setu.core.domain.event.WorkerEvent.CoverageGenerated}
     *                             event for each coverage report {@link
     *                             CoverageArtifactStaging#stage} successfully
     *                             stages, per CLAUDE.md's documented worker
     *                             event set; forwarded to that method
     *                             unchanged, see its Javadoc
     */
    static WorkerResult buildResult(
            WorkerId workerId, ExecutionBatch batch, Path projectRoot, Path workerTargetDir, int exitCode,
            Duration duration, String logTail, boolean terminationRequested, WorkerPort.WorkerEventListener listener
    ) {
        List<CoverageReportReference> coverageReports =
                CoverageArtifactStaging.stage(workerId, listener, workerTargetDir, projectRoot);
        if (terminationRequested) {
            // wasTerminationRequested() reflects that terminate() was called,
            // not that it necessarily caused the container to stop — a
            // natural completion can race a late terminate() call. The
            // message is phrased to avoid asserting causation this adapter
            // cannot prove from the exit code alone.
            FailureDetail failure = new FailureDetail(
                    null,
                    "worker was requested to terminate around the time it finished (container exit code "
                            + exitCode + ")",
                    null);
            // Goes through WorkerResult's own designated crashed(...) factory
            // (the 6-arg overload that accepts coverageReports) rather than
            // the record's raw canonical constructor, now that the core side
            // widened that factory to accept a terminated/crashed worker's
            // own staged exec data (it may well have completed some tests
            // before being told to stop).
            return WorkerResult.crashed(workerId, batch.id(), List.of(), coverageReports, duration, failure);
        }
        List<TestResult> results = collectTestResults(batch, workerTargetDir, exitCode, logTail);
        return WorkerResult.completed(workerId, batch.id(), results, coverageReports, duration);
    }

    /**
     * Builds the batch's test results one {@link TestUnit} at a time,
     * preferring that unit's real Surefire report — recovering true
     * per-method pass/fail/skip outcomes — and falling back to
     * {@link #synthesizeClassLevelResult} only when no report exists for it.
     *
     * @param batch           the batch that ran in this container
     * @param workerTargetDir this worker's per-worker host temp directory,
     *                        where Surefire reports are read from (see
     *                        {@link SurefireReportReader})
     * @param exitCode        the container's exit code, used only by the
     *                        class-level fallback
     * @param logTail         the container's captured log tail, attached to
     *                        the class-level fallback's {@link FailureDetail}
     */
    private static List<TestResult> collectTestResults(
            ExecutionBatch batch, Path workerTargetDir, int exitCode, String logTail
    ) {
        List<TestResult> results = new ArrayList<>();
        for (TestUnit unit : batch.testUnits()) {
            Optional<List<TestResult>> classReport =
                    SurefireReportReader.read(workerTargetDir, unit.testClassName());
            if (classReport.isEmpty()) {
                results.add(synthesizeClassLevelResult(unit, exitCode, logTail));
                continue;
            }
            if (!unit.isMethodLevel()) {
                results.addAll(classReport.get());
                continue;
            }
            // A method-level TestUnit only wants the one matching <testcase>
            // out of its class's full report, not every method in the class.
            classReport.get().stream()
                    .filter(result -> result.testUnitId().value().equals(unit.qualifiedName()))
                    .findFirst()
                    .ifPresentOrElse(results::add, () -> results.add(synthesizeClassLevelResult(unit, exitCode, logTail)));
        }
        return results;
    }

    /**
     * Falls back to one class-level result derived purely from the
     * container's exit code, exactly as {@link DockerWorkerAdapter} always
     * used to before it could read real Surefire reports — used only when a
     * unit's report is entirely missing (e.g. a compile failure prevented
     * Surefire from ever running it).
     */
    private static TestResult synthesizeClassLevelResult(TestUnit unit, int exitCode, String logTail) {
        if (exitCode == 0) {
            return TestResult.passed(unit.id(), Duration.ZERO);
        }
        FailureDetail failure = new FailureDetail(
                "ContainerExitCode",
                "worker container exited with non-zero status " + exitCode
                        + " and no Surefire report was found for " + unit.testClassName(),
                logTail);
        return TestResult.failed(unit.id(), Duration.ZERO, failure);
    }
}
