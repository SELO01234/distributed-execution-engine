package org.setu.adapter.out.docker;

import org.setu.adapter.out.coverage.CoverageReportFormats;
import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.ports.out.WorkerPort;
import org.setu.core.service.ResultAggregator;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Copies a worker's raw JaCoCo coverage artifacts out of its per-worker,
 * about-to-be-deleted {@code target/} directory (see {@code
 * DockerWorkerAdapter#runWorker}, which calls {@link WorkerBatchResultAssembler#buildResult}
 * before {@link TempDirectoryCleanup#deleteRecursivelyQuietly} runs) into
 * locations that survive that cleanup: a persistent, per-worker copy of
 * {@code target/jacoco.exec}, and — once, shared across every worker in the
 * run — a canonical copy of the compiled {@code target/classes} directory.
 *
 * <p>Kept as a small, separate helper in this package (rather than inlined
 * into {@link WorkerBatchResultAssembler}) since it owns a genuinely
 * different concern: staging raw filesystem artifacts for a later, entirely
 * separate merge step ({@code JacocoCoverageMergeAdapter}), as opposed to
 * translating a container's outcome into {@link org.setu.core.domain.TestResult}s.
 *
 * <p><b>Why only one canonical {@code classes/} copy is ever staged.</b> Every
 * worker in a run compiles the exact same read-only, bind-mounted project
 * source with the same worker image (and therefore the same JDK/compiler),
 * so the compiled bytecode under {@code target/classes} is effectively
 * identical across workers — correlating merged coverage data against any
 * one worker's copy is equivalent to correlating it against any other's.
 * {@link #stage} therefore stages the classes directory at most once per run
 * (first worker to finish wins) rather than once per worker, both to avoid
 * redundant copying and because {@link org.setu.core.ports.out.CoverageMergePort}
 * expects exactly one canonical location (see {@link ResultAggregator#COVERAGE_CLASSES_DIRECTORY}).
 * This assumption would not hold for a multi-module project where different
 * workers might run against different modules' distinct {@code target/classes}
 * — out of scope for this project's current single-module support (see
 * CLAUDE.md's project structure).
 *
 * <p><b>Assumes one adapter instance per JVM run.</b> {@link #CLASSES_STAGING_LOCK}
 * is a {@code static} field, deliberately shared JVM-wide rather than scoped
 * to one {@code DockerWorkerAdapter} instance, and the "first worker to
 * finish wins" staging check plus the reset described below are only correct
 * because exactly one {@code DockerWorkerAdapter} (and therefore exactly one
 * coherent set of workers) is ever active per build-runner process — see
 * {@code DockerWorkerAdapter}'s own matching note on {@code
 * coverageClassesDirReset}. A future refactor that let a single JVM run more
 * than one {@code DockerWorkerAdapter} concurrently (e.g. against two
 * different projects at once) would silently break this coordination.
 *
 * <p><b>The canonical directory must be reset once per run.</b> Because the
 * canonical classes directory survives a successful merge (see {@code
 * JacocoCoverageMergeAdapter}, which deliberately leaves it in place), {@link
 * #stage}'s "first worker to finish wins" check alone is only correct
 * <em>within</em> a single run — across runs, it would silently keep staging
 * a prior run's stale classes forever. {@link #resetCanonicalClassesDirectory}
 * exists to be called once, by the caller, before any worker in a new run
 * reaches {@link #stage}; see that method's Javadoc.
 */
final class CoverageArtifactStaging {

    /** Name of JaCoCo's raw execution-data file inside a worker's {@code target/}. */
    static final String JACOCO_EXEC_FILENAME = "jacoco.exec";

    /** Name of the compiled-classes directory inside a worker's {@code target/}. */
    static final String CLASSES_DIR_NAME = "classes";

    static final String COVERAGE_EXEC_FORMAT = CoverageReportFormats.JACOCO_EXEC;

    /**
     * Guards the check-then-copy of the canonical classes directory so that
     * two workers finishing at nearly the same moment (both running on
     * {@link DockerWorkerAdapter}'s own executor, inside this one JVM
     * process) can never concurrently write into the same destination files
     * — which, unlike merely losing a redundant copy, could otherwise
     * corrupt a file if both copies land at once. This only coordinates
     * workers within a single build-runner process; it is not a
     * cross-process lock, which this single-process, single-run tool has no
     * need for.
     */
    private static final Object CLASSES_STAGING_LOCK = new Object();

    private CoverageArtifactStaging() {
    }

    /**
     * Deletes the canonical coverage classes directory (see {@link
     * ResultAggregator#COVERAGE_CLASSES_DIRECTORY}), if it exists, so a fresh
     * run starts with nothing staged in it.
     *
     * <p><b>Why this must exist at all.</b> {@code JacocoCoverageMergeAdapter}
     * deliberately leaves the canonical classes directory in place after a
     * successful merge (only the staged {@code .exec} files are cleaned up —
     * the classes directory has no per-run cleanup owner of its own). Without
     * an explicit reset, a second build-runner invocation against the same
     * project would see {@link #stageClassesIfAbsent}'s {@code Files.exists}
     * check already satisfied by the *previous* run's leftover classes and
     * skip staging entirely — silently correlating that new run's freshly
     * merged {@code .exec} data against stale, possibly-since-edited
     * bytecode from the prior run. Callers (see {@code DockerWorkerAdapter})
     * are expected to invoke this exactly once per run, before the first
     * worker has any chance to call {@link #stage}.
     *
     * @param projectRoot the project's root directory, used only to resolve
     *                    {@link ResultAggregator#COVERAGE_CLASSES_DIRECTORY}
     */
    static void resetCanonicalClassesDirectory(Path projectRoot) {
        Path canonicalClassesDir = projectRoot.resolve(ResultAggregator.COVERAGE_CLASSES_DIRECTORY);
        synchronized (CLASSES_STAGING_LOCK) {
            TempDirectoryCleanup.deleteRecursivelyQuietly(canonicalClassesDir);
        }
    }

    /**
     * Stages this worker's raw coverage artifacts before {@code workerTargetDir}
     * is deleted, returning the {@link CoverageReportReference} list to
     * attach to its {@link org.setu.core.domain.WorkerResult#coverageReports()}.
     *
     * <p>If {@code workerTargetDir/jacoco.exec} is missing — e.g. a compile
     * failure prevented Surefire (and therefore the JaCoCo agent it hosts)
     * from ever running — this gracefully returns an empty list, mirroring
     * {@link WorkerBatchResultAssembler}'s existing missing-Surefire-report
     * fallback pattern; it is not treated as an error.
     *
     * @param workerId        the worker this coverage data belongs to, used
     *                        only to attribute the {@link
     *                        org.setu.core.domain.event.WorkerEvent.CoverageGenerated}
     *                        event emitted below
     * @param listener        notified via a {@link
     *                        org.setu.core.domain.event.WorkerEvent.CoverageGenerated}
     *                        event for each {@link CoverageReportReference}
     *                        this call successfully stages, per CLAUDE.md's
     *                        documented worker event set — emitted the same
     *                        best-effort way every other event source in this
     *                        package emits ({@link WorkerEventListeners#safeEmit})
     * @param workerTargetDir this worker's own per-worker host temp
     *                        directory (see {@code DockerWorkerAdapter#createWorkerTargetDir}),
     *                        about to be deleted by the caller
     * @param projectRoot     the project's root directory, used only to
     *                        resolve {@link ResultAggregator#COVERAGE_CLASSES_DIRECTORY}
     * @return a single-element list wrapping the staged {@code .exec} file
     * as a {@value CoverageReportFormats#JACOCO_EXEC} {@link CoverageReportReference},
     * or an empty list if this worker produced no coverage data
     */
    static List<CoverageReportReference> stage(
            WorkerId workerId, WorkerPort.WorkerEventListener listener, Path workerTargetDir, Path projectRoot
    ) {
        Path execFile = workerTargetDir.resolve(JACOCO_EXEC_FILENAME);
        if (!Files.isRegularFile(execFile)) {
            return List.of();
        }

        Path stagedExec;
        try {
            stagedExec = Files.createTempFile("build-runner-jacoco-", ".exec");
            Files.copy(execFile, stagedExec, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // Best-effort staging only, matching this package's existing
            // graceful-degradation style (e.g. SurefireReportReader,
            // TempDirectoryCleanup): a failure here means this worker's
            // coverage data is simply unavailable to the later merge, not
            // that the worker's own result should be affected.
            return List.of();
        }

        stageClassesIfAbsent(workerTargetDir, projectRoot);

        CoverageReportReference report = new CoverageReportReference(stagedExec, COVERAGE_EXEC_FORMAT);
        WorkerEventListeners.safeEmit(listener, new WorkerEvent.CoverageGenerated(workerId, Instant.now(), report));
        return List.of(report);
    }

    /**
     * Copies {@code workerTargetDir/classes} to {@link ResultAggregator#COVERAGE_CLASSES_DIRECTORY}
     * (resolved against {@code projectRoot}) unless a previous worker has
     * already done so this run — see this class's Javadoc for why any one
     * worker's copy is as good as any other's.
     */
    private static void stageClassesIfAbsent(Path workerTargetDir, Path projectRoot) {
        Path classesSource = workerTargetDir.resolve(CLASSES_DIR_NAME);
        if (!Files.isDirectory(classesSource)) {
            return;
        }
        Path canonicalClassesDir = projectRoot.resolve(ResultAggregator.COVERAGE_CLASSES_DIRECTORY);
        synchronized (CLASSES_STAGING_LOCK) {
            if (Files.exists(canonicalClassesDir)) {
                return;
            }
            try {
                Files.createDirectories(canonicalClassesDir);
                copyDirectoryRecursively(classesSource, canonicalClassesDir);
            } catch (FileAlreadyExistsException e) {
                // Benign: nothing else to do, another worker already staged it.
            } catch (IOException e) {
                // Best-effort: a missing/partial canonical classes directory
                // simply means CoverageMergePort#merge later reports nothing
                // to merge (its own contract already covers that case); it
                // does not affect this worker's own WorkerResult.
            }
        }
    }

    private static void copyDirectoryRecursively(Path source, Path destination) throws IOException {
        try (Stream<Path> paths = Files.walk(source).sorted(Comparator.naturalOrder())) {
            // Iterated as a plain for-each over a method-reference-as-Iterable
            // cast, rather than paths.forEach(...), specifically so the loop
            // body's checked IOException (from Files.copy/createDirectories)
            // can propagate directly out of this try-with-resources. A lambda
            // passed to Stream#forEach cannot declare a checked exception, so
            // that alternative would force wrapping every IOException here in
            // an UncheckedIOException just to unwrap it again at the call
            // site — this form avoids that ceremony entirely.
            for (Path path : (Iterable<Path>) paths::iterator) {
                Path relative = source.relativize(path);
                Path target = destination.resolve(relative.toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
