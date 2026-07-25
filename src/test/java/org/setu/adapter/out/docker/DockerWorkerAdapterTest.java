package org.setu.adapter.out.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.WaitResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.ResourceProfile;
import org.setu.core.domain.TestOutcome;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.ports.out.WorkerPort;
import org.setu.core.service.ResultAggregator;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Exercises {@link DockerWorkerAdapter} entirely against a mocked
 * {@link DockerClient} — no live Docker daemon is required or assumed to be
 * running in this environment. Every docker-java command interface
 * ({@code CreateContainerCmd}, {@code LogContainerCmd}, etc.) is a fluent
 * builder whose {@code withXxx} methods return {@code this}; mocking those
 * with {@link org.mockito.Mockito#RETURNS_SELF} lets the adapter's real
 * fluent call chains run unmodified against the mock.
 */
class DockerWorkerAdapterTest {

    private static final String CONTAINER_ID = "container-123";
    private static final Path PROJECT_PATH = Path.of("some", "project").toAbsolutePath().normalize();

    @Test
    void successfulRunEmitsStartedLogOutputThenFinishedWithEveryTestPassed() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");

        CreateContainerCmd createCmd = stubCreateContainer(dockerClient, CONTAINER_ID);
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID, "line one", "line two");
        stubWaitContainer(dockerClient, CONTAINER_ID, 0);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        List<WorkerEvent> events = new CopyOnWriteArrayList<>();

        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, events::add);
        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);

        assertTrue(result.isSuccessful());
        assertEquals(1, result.testResults().size());
        assertEquals(TestOutcome.PASSED, result.testResults().get(0).outcome());
        assertFalse(result.isCrashed());

        assertInstanceOf(WorkerEvent.Started.class, events.get(0));
        assertInstanceOf(WorkerEvent.LogOutput.class, events.get(1));
        assertEquals("line one", ((WorkerEvent.LogOutput) events.get(1)).line());
        assertInstanceOf(WorkerEvent.LogOutput.class, events.get(2));
        assertEquals("line two", ((WorkerEvent.LogOutput) events.get(2)).line());
        WorkerEvent last = events.get(events.size() - 1);
        assertInstanceOf(WorkerEvent.Finished.class, last);
        assertEquals(result, ((WorkerEvent.Finished) last).result());

        verify(createCmd).withCmd(List.of("org.example.ATest"));
        verify(createCmd).withWorkingDir(DockerWorkerAdapter.CONTAINER_PROJECT_DIR);
        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd).withHostConfig(hostConfigCaptor.capture());
        List<Bind> binds = List.of(hostConfigCaptor.getValue().getBinds());

        Bind sourceBind = bindMountedAt(binds, DockerWorkerAdapter.CONTAINER_PROJECT_DIR);
        assertEquals(PROJECT_PATH.toString(), sourceBind.getPath());
        assertEquals(AccessMode.ro, sourceBind.getAccessMode(),
                "the project source bind mount must be read-only — nothing legitimate writes outside target/");

        Bind targetBind = bindMountedAt(binds, DockerWorkerAdapter.CONTAINER_PROJECT_DIR + "/target");
        assertTrue(targetBind.getPath().contains("build-runner-worker-target-"),
                "the target/ bind should point at this worker's own dedicated temp directory");
        assertFalse(Files.exists(Path.of(targetBind.getPath())),
                "the per-worker target directory must be deleted once the worker has finished");

        assertTrue(binds.stream().anyMatch(bind ->
                bind.getPath().equals(DockerWorkerAdapter.DEFAULT_MAVEN_REPOSITORY_DIR.toString())
                        && bind.getVolume().getPath().equals(DockerWorkerAdapter.CONTAINER_M2_DIR)));
    }

    @Test
    void perWorkerTargetDirectoryIsARealWritableDirectoryWhileTheContainerIsBeingCreated() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");
        Path[] workerTargetDirAtCreationTime = new Path[1];

        CreateContainerCmd createCmd = stubCreateContainer(dockerClient, CONTAINER_ID, hostConfig -> {
            Path targetDir = Path.of(bindMountedAt(
                    List.of(hostConfig.getBinds()), DockerWorkerAdapter.CONTAINER_PROJECT_DIR + "/target").getPath());
            workerTargetDirAtCreationTime[0] = targetDir;
            assertTrue(Files.isDirectory(targetDir), "worker target dir must already exist when the container is created");
            assertTrue(Files.isWritable(targetDir), "worker target dir must be writable when the container is created");
        });
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID);
        stubWaitContainer(dockerClient, CONTAINER_ID, 0);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });
        handle.result().get(5, TimeUnit.SECONDS);

        verify(createCmd).exec();
        assertFalse(Files.exists(workerTargetDirAtCreationTime[0]),
                "worker target dir must be deleted again once the worker has finished");
    }

    @Test
    void perWorkerTargetDirectoryIsCleanedUpEvenWhenContainerCreationFails() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");

        stubInspectImage(dockerClient, Map.of());
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd(anyString())).thenReturn(createCmd);
        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        when(createCmd.withHostConfig(hostConfigCaptor.capture())).thenReturn(createCmd);
        when(createCmd.exec()).thenThrow(new NotFoundException("no such image: build-runner/worker:test"));

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });
        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);

        assertTrue(result.isCrashed());
        Path workerTargetDir = Path.of(bindMountedAt(
                List.of(hostConfigCaptor.getValue().getBinds()), DockerWorkerAdapter.CONTAINER_PROJECT_DIR + "/target")
                .getPath());
        assertFalse(Files.exists(workerTargetDir),
                "the per-worker target directory must not leak even when createContainerCmd(...).exec() itself fails");
    }

    @Test
    void nonZeroExitCodeMarksEveryTestInBatchAsFailedRatherThanCrashingTheWorker() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = new ExecutionBatch(new BatchId("batch-multi"), List.of(
                TestUnit.ofClass(new TestUnitId("org.example.ATest"), "org.example.ATest"),
                TestUnit.ofClass(new TestUnitId("org.example.BTest"), "org.example.BTest")));

        stubCreateContainer(dockerClient, CONTAINER_ID);
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID, "AssertionError: expected true");
        stubWaitContainer(dockerClient, CONTAINER_ID, 1);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });
        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);

        assertFalse(result.isCrashed(), "a non-zero exit is a test failure, not a worker crash");
        assertEquals(2, result.testResults().size());
        assertTrue(result.testResults().stream().allMatch(TestResult::isFailure));
        assertEquals(2, result.failedCount());
        result.testResults().forEach(testResult ->
                assertTrue(testResult.failureDetail().orElseThrow().message().contains("non-zero status 1")));
    }

    @Test
    void realSurefireReportsOverrideTheExitCodeSynthesisSoAPassingClassStaysPassedEvenWhenAnotherClassInTheBatchFails()
            throws Exception {
        ExecutionBatch batch = new ExecutionBatch(new BatchId("batch-multi"), List.of(
                TestUnit.ofClass(new TestUnitId("com.example.GoodTest"), "com.example.GoodTest"),
                TestUnit.ofClass(new TestUnitId("com.example.BadTest"), "com.example.BadTest")));

        DockerClient dockerClient = mock(DockerClient.class);
        // The container is never actually run in this test (DockerClient is
        // mocked), so the Surefire reports a real "mvn test" would have
        // written into the per-worker target directory are written here
        // instead, into that same real (but otherwise empty) temp directory,
        // as soon as its path is known — see stubCreateContainer's
        // onHostConfigKnown hook.
        stubCreateContainer(dockerClient, CONTAINER_ID, hostConfig -> {
            Path workerTargetDir = Path.of(bindMountedAt(
                    List.of(hostConfig.getBinds()), DockerWorkerAdapter.CONTAINER_PROJECT_DIR + "/target").getPath());
            writeSurefireReportQuietly(workerTargetDir, "com.example.GoodTest", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <testsuite name="com.example.GoodTest" tests="1" failures="0" errors="0" skipped="0" time="0.01">
                        <testcase name="passes" classname="com.example.GoodTest" time="0.01"/>
                    </testsuite>
                    """);
            writeSurefireReportQuietly(workerTargetDir, "com.example.BadTest", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <testsuite name="com.example.BadTest" tests="1" failures="1" errors="0" skipped="0" time="0.02">
                        <testcase name="fails" classname="com.example.BadTest" time="0.02">
                            <failure message="boom" type="org.opentest4j.AssertionFailedError">boom</failure>
                        </testcase>
                    </testsuite>
                    """);
        });
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID);
        // --fail-at-end makes the overall Maven exit code non-zero because
        // BadTest failed, even though GoodTest genuinely passed.
        stubWaitContainer(dockerClient, CONTAINER_ID, 1);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });
        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);

        assertFalse(result.isCrashed());
        assertEquals(2, result.testResults().size());
        assertEquals(1, result.passedCount(),
                "GoodTest's real report should mark it passed despite the container's non-zero exit code");
        assertEquals(1, result.failedCount());
        TestResult good = result.testResults().stream()
                .filter(r -> r.testUnitId().value().equals("com.example.GoodTest#passes"))
                .findFirst().orElseThrow();
        assertEquals(TestOutcome.PASSED, good.outcome());
        TestResult bad = result.testResults().stream()
                .filter(r -> r.testUnitId().value().equals("com.example.BadTest#fails"))
                .findFirst().orElseThrow();
        assertEquals(TestOutcome.FAILED, bad.outcome());
        assertEquals("boom", bad.failureDetail().orElseThrow().message());
    }

    @Test
    void fallsBackToClassLevelSynthesisWhenNoSurefireReportExistsForAUnit() throws Exception {
        // The worker's per-worker target directory has no surefire-reports
        // at all, simulating a compile failure that prevented Surefire from
        // ever running.
        ExecutionBatch batch = singleUnitBatch("batch-a", "com.example.NeverCompiledTest");

        DockerClient dockerClient = mock(DockerClient.class);
        stubCreateContainer(dockerClient, CONTAINER_ID);
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID, "compilation failure");
        stubWaitContainer(dockerClient, CONTAINER_ID, 1);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });
        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);

        assertFalse(result.isCrashed());
        assertEquals(1, result.testResults().size());
        assertEquals(TestOutcome.FAILED, result.testResults().get(0).outcome());
        assertTrue(result.testResults().get(0).failureDetail().orElseThrow().message().contains("no Surefire report was found"));
    }

    /**
     * Writes a Surefire report directly into a worker's per-worker target
     * directory, mirroring what a real {@code mvn test} run would have
     * produced at {@code <workerTargetDir>/surefire-reports/TEST-<class>.xml}.
     * Swallows {@link IOException} rather than declaring {@code throws}
     * because it is called from inside a Mockito {@code doAnswer}/lambda
     * where checked exceptions are awkward to propagate; any failure here
     * would simply surface as a missing report and a fallback synthesized
     * result, which would fail the calling test's own assertions anyway.
     */
    private static void writeSurefireReportQuietly(Path workerTargetDir, String className, String xml) {
        try {
            Path reportDir = workerTargetDir.resolve("surefire-reports");
            Files.createDirectories(reportDir);
            Files.writeString(reportDir.resolve("TEST-" + className + ".xml"), xml);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Exercises {@link DockerWorkerAdapter#runWorker} actually invoking
     * {@link CoverageArtifactStaging#stage} end-to-end (not just {@link
     * CoverageArtifactStagingTest}'s isolated unit tests of the staging logic
     * alone): a {@code jacoco.exec} file (and a compiled-classes directory)
     * written directly into the worker's per-worker target directory — via
     * {@code stubCreateContainer}'s {@code onHostConfigKnown} hook, exactly
     * as {@link #writeSurefireReportQuietly} already simulates a real Surefire
     * report for other tests in this class — must survive {@code
     * workerTargetDir}'s own deletion and end up on the final {@link
     * WorkerResult#coverageReports()}, and staging it must emit a {@link
     * WorkerEvent.CoverageGenerated} event.
     */
    @Test
    void coverageArtifactsWrittenIntoWorkerTargetDirAreStagedAndReflectedInTheFinalResult(@TempDir Path projectRoot)
            throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");

        stubCreateContainer(dockerClient, CONTAINER_ID, hostConfig -> {
            Path workerTargetDir = Path.of(bindMountedAt(
                    List.of(hostConfig.getBinds()), DockerWorkerAdapter.CONTAINER_PROJECT_DIR + "/target").getPath());
            writeCoverageArtifactsQuietly(workerTargetDir, "Foo");
        });
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID);
        stubWaitContainer(dockerClient, CONTAINER_ID, 0);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        List<WorkerEvent> events = new CopyOnWriteArrayList<>();

        WorkerPort.WorkerHandle handle = adapter.submit(batch, projectRoot, events::add);
        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);

        assertEquals(1, result.coverageReports().size());
        CoverageReportReference report = result.coverageReports().get(0);
        assertEquals(CoverageArtifactStaging.COVERAGE_EXEC_FORMAT, report.format());
        assertTrue(Files.exists(report.location()),
                "the staged exec file must survive even after the worker's own per-worker target dir is deleted");

        assertTrue(events.stream().anyMatch(WorkerEvent.CoverageGenerated.class::isInstance),
                "runWorker must emit a CoverageGenerated event once coverage data is staged, per CLAUDE.md's "
                        + "documented worker events");
    }

    /**
     * Proves {@link DockerWorkerAdapter#resetCoverageClassesDirectoryOnce} is
     * genuinely wired into {@link DockerWorkerAdapter#runWorker} (and not just
     * unit-tested in isolation, see {@link CoverageArtifactStagingTest}): a
     * canonical coverage classes directory pre-populated with a stale
     * leftover class — simulating an earlier build-runner run against this
     * same project — must be wiped by the time this run's own worker stages
     * its own fresh classes.
     */
    @Test
    void runWorkerResetsTheCanonicalCoverageClassesDirectoryOnceBeforeStagingAnyNewClasses(@TempDir Path projectRoot)
            throws Exception {
        Path canonicalClassesDir = projectRoot.resolve(ResultAggregator.COVERAGE_CLASSES_DIRECTORY);
        Files.createDirectories(canonicalClassesDir);
        Files.writeString(canonicalClassesDir.resolve("StaleFromPreviousRun.class"), "stale-from-a-previous-run");

        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");

        stubCreateContainer(dockerClient, CONTAINER_ID, hostConfig -> {
            Path workerTargetDir = Path.of(bindMountedAt(
                    List.of(hostConfig.getBinds()), DockerWorkerAdapter.CONTAINER_PROJECT_DIR + "/target").getPath());
            writeCoverageArtifactsQuietly(workerTargetDir, "FreshClass");
        });
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID);
        stubWaitContainer(dockerClient, CONTAINER_ID, 0);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, projectRoot, event -> { });
        handle.result().get(5, TimeUnit.SECONDS);

        assertFalse(Files.exists(canonicalClassesDir.resolve("StaleFromPreviousRun.class")),
                "resetCoverageClassesDirectoryOnce must have deleted the stale leftover before this worker "
                        + "staged its own classes");
        assertTrue(Files.exists(canonicalClassesDir.resolve("FreshClass.class")),
                "this worker's own classes must be staged after the reset");
    }

    /**
     * Writes a fake {@code jacoco.exec} file and a compiled-classes directory
     * directly into a worker's per-worker target directory, mirroring what a
     * real {@code mvn test} run with the JaCoCo agent attached would have
     * produced. Swallows {@link IOException} for the same reason {@link
     * #writeSurefireReportQuietly} does: this runs from inside a Mockito
     * {@code doAnswer}/lambda where checked exceptions are awkward to
     * propagate.
     */
    private static void writeCoverageArtifactsQuietly(Path workerTargetDir, String classFileBaseName) {
        try {
            Files.writeString(workerTargetDir.resolve(CoverageArtifactStaging.JACOCO_EXEC_FILENAME), "fake-exec-data");
            Path classesDir = Files.createDirectories(workerTargetDir.resolve(CoverageArtifactStaging.CLASSES_DIR_NAME));
            Files.writeString(classesDir.resolve(classFileBaseName + ".class"), "fake-bytecode");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void exceptionDuringContainerCreationProducesACrashedResultNotAFailedFuture() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");

        stubInspectImage(dockerClient, Map.of());
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd(anyString())).thenReturn(createCmd);
        when(createCmd.exec()).thenThrow(new NotFoundException("no such image: build-runner/worker:test"));

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });

        // Must complete with a value, never exceptionally.
        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);

        assertTrue(result.isCrashed());
        assertTrue(result.testResults().isEmpty());
        assertTrue(result.workerFailureDetail().orElseThrow().message().contains("no such image"));
    }

    @Test
    void terminateStopsTheContainerAndIsSafeToCallTwiceOrAfterNaturalCompletion() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");

        stubCreateContainer(dockerClient, CONTAINER_ID);
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        StopContainerCmd stopCmd = mock(StopContainerCmd.class, RETURNS_SELF);
        when(dockerClient.stopContainerCmd(CONTAINER_ID)).thenReturn(stopCmd);
        CountDownLatch stopRequested = new CountDownLatch(1);
        doAnswer(invocation -> {
            stopRequested.countDown();
            return null;
        }).when(stopCmd).exec();

        // waitContainerCmd blocks until terminate() actually issues the stop,
        // simulating a container that only exits once asked to stop.
        WaitContainerCmd waitCmd = mock(WaitContainerCmd.class, RETURNS_SELF);
        when(dockerClient.waitContainerCmd(CONTAINER_ID)).thenReturn(waitCmd);
        doAnswer(invocation -> {
            WaitContainerResultCallback callback = invocation.getArgument(0);
            assertTrue(stopRequested.await(5, TimeUnit.SECONDS), "terminate() never issued a stop");
            callback.onNext(waitResponseWithStatusCode(137));
            callback.onComplete();
            return callback;
        }).when(waitCmd).exec(any());

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test");
        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });

        // Called immediately: may race ahead of container creation, which is
        // exactly the race DockerContainerWorkerHandle must handle safely.
        handle.terminate();
        handle.terminate();

        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);
        assertTrue(result.isCrashed(), "an early-terminated worker is reported as a crash, not a test failure");
        assertTrue(result.workerFailureDetail().orElseThrow().message().contains("terminate"));

        verify(stopCmd, times(1)).exec();

        // Safe no-op after the worker has already finished.
        handle.terminate();
        verify(stopCmd, times(1)).exec();
    }

    @Test
    void submitReturnsBeforeTheContainerIsKnownToHaveFinished() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");

        stubCreateContainer(dockerClient, CONTAINER_ID);
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        CountDownLatch releaseContainerExit = new CountDownLatch(1);
        WaitContainerCmd waitCmd = mock(WaitContainerCmd.class, RETURNS_SELF);
        when(dockerClient.waitContainerCmd(CONTAINER_ID)).thenReturn(waitCmd);
        doAnswer(invocation -> {
            WaitContainerResultCallback callback = invocation.getArgument(0);
            assertTrue(releaseContainerExit.await(5, TimeUnit.SECONDS));
            callback.onNext(waitResponseWithStatusCode(0));
            callback.onComplete();
            return callback;
        }).when(waitCmd).exec(any());

        // A real, multi-threaded executor: submit() must return on the
        // calling thread before the background container work finishes.
        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });

        assertFalse(handle.result().isDone(), "submit() must not block until the worker finishes");

        releaseContainerExit.countDown();
        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);
        assertTrue(result.isSuccessful());
    }

    @Test
    void describeAvailableCapacityReadsNCpuAndMemTotalFromDockerInfo() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubInfo(dockerClient, 8, 17_179_869_184L);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        ResourceProfile capacity = adapter.describeAvailableCapacity();

        assertEquals(new ResourceProfile(8, 17_179_869_184L), capacity);
    }

    @Test
    void describeAvailableCapacityThrowsClearExceptionWhenNCpuIsNull() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubInfo(dockerClient, null, 17_179_869_184L);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);

        assertThrows(IllegalStateException.class, adapter::describeAvailableCapacity);
    }

    @Test
    void describeAvailableCapacityThrowsClearExceptionWhenMemTotalIsNull() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubInfo(dockerClient, 8, null);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);

        assertThrows(IllegalStateException.class, adapter::describeAvailableCapacity);
    }

    @Test
    void describePerWorkerCostParsesLabelsFromInspectImage() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubInspectImage(dockerClient, Map.of(
                DockerWorkerAdapter.LABEL_CPU_CORES, "2",
                DockerWorkerAdapter.LABEL_MEMORY_MB, "2048"));

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        ResourceProfile cost = adapter.describePerWorkerCost();

        assertEquals(new ResourceProfile(2, 2048L * 1024 * 1024), cost);
        // Cached: a second call must not re-inspect the image.
        adapter.describePerWorkerCost();
        verify(dockerClient, times(1)).inspectImageCmd(anyString());
    }

    @Test
    void describePerWorkerCostFallsBackToDefaultsWhenLabelsAreMissing() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubInspectImage(dockerClient, Map.of());

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        ResourceProfile cost = adapter.describePerWorkerCost();

        assertEquals(new ResourceProfile(
                DockerWorkerAdapter.DEFAULT_PER_WORKER_CPU_CORES,
                DockerWorkerAdapter.DEFAULT_PER_WORKER_MEMORY_MB * 1024 * 1024), cost);
    }

    @Test
    void describePerWorkerCostFallsBackToDefaultsWhenLabelsAreUnparseable() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubInspectImage(dockerClient, Map.of(
                DockerWorkerAdapter.LABEL_CPU_CORES, "not-a-number",
                DockerWorkerAdapter.LABEL_MEMORY_MB, "0"));

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        ResourceProfile cost = adapter.describePerWorkerCost();

        assertEquals(new ResourceProfile(
                DockerWorkerAdapter.DEFAULT_PER_WORKER_CPU_CORES,
                DockerWorkerAdapter.DEFAULT_PER_WORKER_MEMORY_MB * 1024 * 1024), cost);
    }

    @Test
    void describePerWorkerCostReturnsExplicitCostWithoutInspectingTheImage() {
        DockerClient dockerClient = mock(DockerClient.class);
        ResourceProfile explicitCost = new ResourceProfile(4, 4096L * 1024 * 1024);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run, explicitCost);
        ResourceProfile cost = adapter.describePerWorkerCost();

        assertEquals(explicitCost, cost);
        verify(dockerClient, never()).inspectImageCmd(anyString());
    }

    @Test
    void threeArgConstructorWithExplicitCostUsesADefaultExecutorAndSkipsLabelInspection() {
        DockerClient dockerClient = mock(DockerClient.class);
        ResourceProfile explicitCost = new ResourceProfile(1, 512L * 1024 * 1024);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", explicitCost);

        assertEquals(explicitCost, adapter.describePerWorkerCost());
        verify(dockerClient, never()).inspectImageCmd(anyString());
    }

    @Test
    void createContainerEnforcesAnExplicitCostRatherThanInspectingTheImage() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");
        ResourceProfile explicitCost = new ResourceProfile(3, 3072L * 1024 * 1024);

        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd(anyString())).thenReturn(createCmd);
        CreateContainerResponse response = new CreateContainerResponse();
        response.setId(CONTAINER_ID);
        when(createCmd.exec()).thenReturn(response);
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID);
        stubWaitContainer(dockerClient, CONTAINER_ID, 0);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run, explicitCost);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });
        handle.result().get(5, TimeUnit.SECONDS);

        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd).withHostConfig(hostConfigCaptor.capture());
        HostConfig hostConfig = hostConfigCaptor.getValue();
        assertEquals(explicitCost.cpuCores() * 1_000_000_000L, hostConfig.getNanoCPUs());
        assertEquals(explicitCost.memoryBytes(), hostConfig.getMemory());
        verify(dockerClient, never()).inspectImageCmd(anyString());
    }

    @Test
    void createContainerEnforcesTheSameCpuAndMemoryLimitsDescribePerWorkerCostReports() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecutionBatch batch = singleUnitBatch("batch-a", "org.example.ATest");

        CreateContainerCmd createCmd = stubCreateContainer(dockerClient, CONTAINER_ID);
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID);
        stubWaitContainer(dockerClient, CONTAINER_ID, 0);
        stubRemoveContainer(dockerClient, CONTAINER_ID);
        // Overrides stubCreateContainer's default empty-labels inspectImageCmd
        // stub with real values, since Mockito's most recent stub wins.
        stubInspectImage(dockerClient, Map.of(
                DockerWorkerAdapter.LABEL_CPU_CORES, "2",
                DockerWorkerAdapter.LABEL_MEMORY_MB, "2048"));

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        ResourceProfile expectedCost = adapter.describePerWorkerCost();

        WorkerPort.WorkerHandle handle = adapter.submit(batch, PROJECT_PATH, event -> { });
        handle.result().get(5, TimeUnit.SECONDS);

        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd).withHostConfig(hostConfigCaptor.capture());
        HostConfig hostConfig = hostConfigCaptor.getValue();
        assertEquals(expectedCost.cpuCores() * 1_000_000_000L, hostConfig.getNanoCPUs());
        assertEquals(expectedCost.memoryBytes(), hostConfig.getMemory());
        // Only ever inspected once, even though both describePerWorkerCost()
        // and createContainer() (via submit()) needed the value.
        verify(dockerClient, times(1)).inspectImageCmd(anyString());
    }

    private static void stubInfo(DockerClient dockerClient, Integer ncpu, Long memTotal) {
        InfoCmd infoCmd = mock(InfoCmd.class, RETURNS_SELF);
        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        Info info = new Info().withNCPU(ncpu).withMemTotal(memTotal);
        when(infoCmd.exec()).thenReturn(info);
    }

    private static void stubInspectImage(DockerClient dockerClient, Map<String, String> labels) {
        InspectImageCmd inspectCmd = mock(InspectImageCmd.class, RETURNS_SELF);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectCmd);
        InspectImageResponse response = new InspectImageResponse().withConfig(new ContainerConfig().withLabels(labels));
        when(inspectCmd.exec()).thenReturn(response);
    }

    private static ExecutionBatch singleUnitBatch(String batchId, String className) {
        TestUnit unit = TestUnit.ofClass(new TestUnitId(className), className);
        return new ExecutionBatch(new BatchId(batchId), List.of(unit));
    }

    private static Bind bindMountedAt(List<Bind> binds, String containerPath) {
        return binds.stream()
                .filter(bind -> bind.getVolume().getPath().equals(containerPath))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no bind mounted at " + containerPath));
    }

    private static CreateContainerCmd stubCreateContainer(DockerClient dockerClient, String containerId) {
        return stubCreateContainer(dockerClient, containerId, hostConfig -> { });
    }

    /**
     * Same as {@link #stubCreateContainer(DockerClient, String)}, but also
     * hands the test {@code onHostConfigKnown} callback the real
     * {@link HostConfig} passed to {@code withHostConfig(...)} right before
     * {@code exec()} returns — e.g. so a test can locate the per-worker
     * target-directory bind's real (temp-directory) path and either inspect
     * it (it already exists on disk by this point, see {@code
     * DockerWorkerAdapter#createWorkerTargetDir}) or write files into it to
     * simulate what a real container would have produced, such as a Surefire
     * report.
     */
    private static CreateContainerCmd stubCreateContainer(
            DockerClient dockerClient, String containerId, Consumer<HostConfig> onHostConfigKnown
    ) {
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd(anyString())).thenReturn(createCmd);
        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        when(createCmd.withHostConfig(hostConfigCaptor.capture())).thenReturn(createCmd);
        CreateContainerResponse response = new CreateContainerResponse();
        response.setId(containerId);
        doAnswer(invocation -> {
            onHostConfigKnown.accept(hostConfigCaptor.getValue());
            return response;
        }).when(createCmd).exec();
        // createContainer() now calls describePerWorkerCost(), which inspects
        // the image, before it ever calls createContainerCmd(...).exec() —
        // stub a harmless empty-labels response by default (falls back to the
        // DEFAULT_PER_WORKER_* constants) so tests that don't care about the
        // resource-cost values still get a working container-creation path.
        // A test that does care can call stubInspectImage(...) again
        // afterwards to override this with specific label values.
        stubInspectImage(dockerClient, Map.of());
        return createCmd;
    }

    private static void stubStartContainer(DockerClient dockerClient, String containerId) {
        StartContainerCmd startCmd = mock(StartContainerCmd.class, RETURNS_SELF);
        when(dockerClient.startContainerCmd(containerId)).thenReturn(startCmd);
    }

    private static void stubLogStream(DockerClient dockerClient, String containerId, String... lines) {
        LogContainerCmd logCmd = mock(LogContainerCmd.class, RETURNS_SELF);
        when(dockerClient.logContainerCmd(containerId)).thenReturn(logCmd);
        doAnswer(invocation -> {
            ResultCallback<Frame> callback = invocation.getArgument(0);
            callback.onStart(() -> { });
            for (String line : lines) {
                callback.onNext(new Frame(StreamType.STDOUT, (line + "\n").getBytes(StandardCharsets.UTF_8)));
            }
            callback.onComplete();
            return callback;
        }).when(logCmd).exec(any());
    }

    private static void stubWaitContainer(DockerClient dockerClient, String containerId, int exitCode) {
        WaitContainerCmd waitCmd = mock(WaitContainerCmd.class, RETURNS_SELF);
        when(dockerClient.waitContainerCmd(containerId)).thenReturn(waitCmd);
        doAnswer(invocation -> {
            WaitContainerResultCallback callback = invocation.getArgument(0);
            callback.onStart(() -> { });
            callback.onNext(waitResponseWithStatusCode(exitCode));
            callback.onComplete();
            return callback;
        }).when(waitCmd).exec(any());
    }

    private static void stubRemoveContainer(DockerClient dockerClient, String containerId) {
        RemoveContainerCmd removeCmd = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(dockerClient.removeContainerCmd(containerId)).thenReturn(removeCmd);
    }

    /**
     * {@link WaitResponse#statusCode} is populated only by Jackson during a
     * real deserialization of the daemon's JSON response, via a private
     * field with no public setter. Reflection is the only way to construct
     * one with a specific status code for a test double.
     */
    private static WaitResponse waitResponseWithStatusCode(int statusCode) throws Exception {
        WaitResponse response = new WaitResponse();
        Field field = WaitResponse.class.getDeclaredField("statusCode");
        field.setAccessible(true);
        field.set(response, statusCode);
        return response;
    }
}
