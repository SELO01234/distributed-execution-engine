package org.setu.adapter.out.docker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.service.ResultAggregator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises {@link CoverageArtifactStaging} directly (package-private, so
 * this test lives in the same package). The central scenario proves the
 * cross-run staleness bug this class's {@code resetCanonicalClassesDirectory}
 * method exists to prevent: without an explicit reset between runs, a second
 * build-runner invocation against the same project would silently keep
 * analyzing merged coverage data against a stale, prior run's compiled
 * classes (see {@link DockerWorkerAdapter#resetCoverageClassesDirectoryOnce}
 * for where this is wired into the real worker lifecycle).
 */
class CoverageArtifactStagingTest {

    private static final WorkerId WORKER_ID = new WorkerId("worker-under-test");

    @Test
    void stageCopiesExecFileAndClassesDirectoryOnFirstCall(@TempDir Path projectRoot) throws IOException {
        Path workerTargetDir = Files.createDirectory(projectRoot.resolve("worker-target"));
        Files.writeString(workerTargetDir.resolve(CoverageArtifactStaging.JACOCO_EXEC_FILENAME), "fake-exec-data");
        Path classesDir = Files.createDirectories(workerTargetDir.resolve(CoverageArtifactStaging.CLASSES_DIR_NAME));
        Files.writeString(classesDir.resolve("Foo.class"), "fake-bytecode-run-1");
        List<WorkerEvent> events = new CopyOnWriteArrayList<>();

        List<CoverageReportReference> reports =
                CoverageArtifactStaging.stage(WORKER_ID, events::add, workerTargetDir, projectRoot);

        assertEquals(1, reports.size());
        assertEquals(CoverageArtifactStaging.COVERAGE_EXEC_FORMAT, reports.get(0).format());
        assertTrue(Files.exists(reports.get(0).location()), "the staged exec file must actually exist");

        Path canonicalClassesDir = projectRoot.resolve(ResultAggregator.COVERAGE_CLASSES_DIRECTORY);
        assertTrue(Files.exists(canonicalClassesDir.resolve("Foo.class")));

        assertEquals(1, events.size(), "a successfully staged report must emit exactly one CoverageGenerated event");
        assertInstanceOf(WorkerEvent.CoverageGenerated.class, events.get(0));
        assertEquals(reports.get(0), ((WorkerEvent.CoverageGenerated) events.get(0)).report());
    }

    @Test
    void stageSkipsCopyingClassesOnceAlreadyStagedThisRun(@TempDir Path projectRoot) throws IOException {
        Path workerTargetDirOne = Files.createDirectory(projectRoot.resolve("worker-1"));
        Files.writeString(workerTargetDirOne.resolve(CoverageArtifactStaging.JACOCO_EXEC_FILENAME), "exec-1");
        Path classesDirOne = Files.createDirectories(workerTargetDirOne.resolve(CoverageArtifactStaging.CLASSES_DIR_NAME));
        Files.writeString(classesDirOne.resolve("Foo.class"), "run-1-bytecode");
        CoverageArtifactStaging.stage(WORKER_ID, event -> { }, workerTargetDirOne, projectRoot);

        Path workerTargetDirTwo = Files.createDirectory(projectRoot.resolve("worker-2"));
        Files.writeString(workerTargetDirTwo.resolve(CoverageArtifactStaging.JACOCO_EXEC_FILENAME), "exec-2");
        Path classesDirTwo = Files.createDirectories(workerTargetDirTwo.resolve(CoverageArtifactStaging.CLASSES_DIR_NAME));
        Files.writeString(classesDirTwo.resolve("Bar.class"), "run-1-worker-2-bytecode");
        CoverageArtifactStaging.stage(WORKER_ID, event -> { }, workerTargetDirTwo, projectRoot);

        Path canonicalClassesDir = projectRoot.resolve(ResultAggregator.COVERAGE_CLASSES_DIRECTORY);
        assertTrue(Files.exists(canonicalClassesDir.resolve("Foo.class")),
                "first worker's classes must have been staged");
        assertFalse(Files.exists(canonicalClassesDir.resolve("Bar.class")),
                "second worker within the SAME run must not re-stage — first worker already won");
    }

    @Test
    void resetCanonicalClassesDirectoryDeletesAnExistingPopulatedDirectory(@TempDir Path projectRoot) throws IOException {
        Path canonicalClassesDir = projectRoot.resolve(ResultAggregator.COVERAGE_CLASSES_DIRECTORY);
        Files.createDirectories(canonicalClassesDir);
        Files.writeString(canonicalClassesDir.resolve("Leftover.class"), "stale-from-a-previous-run");
        assertTrue(Files.exists(canonicalClassesDir));

        CoverageArtifactStaging.resetCanonicalClassesDirectory(projectRoot);

        assertFalse(Files.exists(canonicalClassesDir), "the canonical directory itself must be gone after reset");
    }

    @Test
    void resetCanonicalClassesDirectoryIsANoOpWhenNothingExistsYet(@TempDir Path projectRoot) {
        // Must not throw even though nothing has ever been staged — the
        // very first run of a project has no canonical directory to reset.
        CoverageArtifactStaging.resetCanonicalClassesDirectory(projectRoot);

        Path canonicalClassesDir = projectRoot.resolve(ResultAggregator.COVERAGE_CLASSES_DIRECTORY);
        assertFalse(Files.exists(canonicalClassesDir));
    }

    /**
     * The bug this whole feature exists to fix: "run 1" stages classes
     * reflecting one version of the source; the project is then edited and
     * "run 2" starts. Without {@link CoverageArtifactStaging#resetCanonicalClassesDirectory}
     * being called between the two runs, {@link CoverageArtifactStaging#stage}'s
     * own "already staged" check would see run 1's leftover directory and
     * silently skip staging run 2's fresh classes — leaving run 2's merge
     * analyzing its new {@code .exec} data against run 1's stale bytecode.
     * This test drives exactly that two-run sequence, WITH the reset in
     * between (mirroring what {@code DockerWorkerAdapter} now does once per
     * adapter instance / once per run), and asserts run 1's class file is
     * completely gone and only run 2's is present afterward.
     */
    @Test
    void resetBeforeASecondRunPreventsTheFirstRunsStaleClassesFromLeakingIntoIt(@TempDir Path projectRoot)
            throws IOException {
        // --- Run 1 ---
        Path run1WorkerTargetDir = Files.createDirectory(projectRoot.resolve("run-1-worker"));
        Files.writeString(run1WorkerTargetDir.resolve(CoverageArtifactStaging.JACOCO_EXEC_FILENAME), "run-1-exec");
        Path run1ClassesDir = Files.createDirectories(run1WorkerTargetDir.resolve(CoverageArtifactStaging.CLASSES_DIR_NAME));
        Files.writeString(run1ClassesDir.resolve("Foo.class"), "run-1-bytecode-before-edit");
        CoverageArtifactStaging.stage(WORKER_ID, event -> { }, run1WorkerTargetDir, projectRoot);

        Path canonicalClassesDir = projectRoot.resolve(ResultAggregator.COVERAGE_CLASSES_DIRECTORY);
        assertTrue(Files.exists(canonicalClassesDir.resolve("Foo.class")), "run 1 must have staged its classes");

        // --- Between runs: the project's source is edited, then build-runner
        // starts a fresh run. DockerWorkerAdapter resets the canonical
        // directory exactly once, before any run-2 worker can stage. ---
        CoverageArtifactStaging.resetCanonicalClassesDirectory(projectRoot);
        assertFalse(Files.exists(canonicalClassesDir),
                "reset must remove run 1's leftover directory before run 2 stages anything");

        // --- Run 2, against the edited source: Foo.class now compiles
        // differently, and a Bar.class is new. ---
        Path run2WorkerTargetDir = Files.createDirectory(projectRoot.resolve("run-2-worker"));
        Files.writeString(run2WorkerTargetDir.resolve(CoverageArtifactStaging.JACOCO_EXEC_FILENAME), "run-2-exec");
        Path run2ClassesDir = Files.createDirectories(run2WorkerTargetDir.resolve(CoverageArtifactStaging.CLASSES_DIR_NAME));
        Files.writeString(run2ClassesDir.resolve("Foo.class"), "run-2-bytecode-after-edit");
        Files.writeString(run2ClassesDir.resolve("Bar.class"), "run-2-new-class");
        CoverageArtifactStaging.stage(WORKER_ID, event -> { }, run2WorkerTargetDir, projectRoot);

        assertTrue(Files.exists(canonicalClassesDir.resolve("Foo.class")));
        assertTrue(Files.exists(canonicalClassesDir.resolve("Bar.class")), "run 2's new class must be present");
        assertEquals("run-2-bytecode-after-edit", Files.readString(canonicalClassesDir.resolve("Foo.class")),
                "run 2's Foo.class content must win — run 1's stale version must not linger");
    }
}
