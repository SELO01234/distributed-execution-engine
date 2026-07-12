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
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.ResourceProfile;
import org.setu.core.domain.TestOutcome;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.ports.out.WorkerPort;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
        assertTrue(binds.stream().anyMatch(bind ->
                bind.getPath().equals(PROJECT_PATH.toString())
                        && bind.getVolume().getPath().equals(DockerWorkerAdapter.CONTAINER_PROJECT_DIR)));
        assertTrue(binds.stream().anyMatch(bind ->
                bind.getPath().equals(DockerWorkerAdapter.DEFAULT_MAVEN_REPOSITORY_DIR.toString())
                        && bind.getVolume().getPath().equals(DockerWorkerAdapter.CONTAINER_M2_DIR)));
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
    void realSurefireReportsOverrideTheExitCodeSynthesisSoAPassingClassStaysPassedEvenWhenAnotherClassInTheBatchFails(
            @TempDir Path projectPath
    ) throws Exception {
        ExecutionBatch batch = new ExecutionBatch(new BatchId("batch-multi"), List.of(
                TestUnit.ofClass(new TestUnitId("com.example.GoodTest"), "com.example.GoodTest"),
                TestUnit.ofClass(new TestUnitId("com.example.BadTest"), "com.example.BadTest")));
        writeSurefireReport(projectPath, "com.example.GoodTest", """
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuite name="com.example.GoodTest" tests="1" failures="0" errors="0" skipped="0" time="0.01">
                    <testcase name="passes" classname="com.example.GoodTest" time="0.01"/>
                </testsuite>
                """);
        writeSurefireReport(projectPath, "com.example.BadTest", """
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuite name="com.example.BadTest" tests="1" failures="1" errors="0" skipped="0" time="0.02">
                    <testcase name="fails" classname="com.example.BadTest" time="0.02">
                        <failure message="boom" type="org.opentest4j.AssertionFailedError">boom</failure>
                    </testcase>
                </testsuite>
                """);

        DockerClient dockerClient = mock(DockerClient.class);
        stubCreateContainer(dockerClient, CONTAINER_ID);
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID);
        // --fail-at-end makes the overall Maven exit code non-zero because
        // BadTest failed, even though GoodTest genuinely passed.
        stubWaitContainer(dockerClient, CONTAINER_ID, 1);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, projectPath, event -> { });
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
    void fallsBackToClassLevelSynthesisWhenNoSurefireReportExistsForAUnit(@TempDir Path projectPath) throws Exception {
        // projectPath has no target/surefire-reports at all, simulating a
        // compile failure that prevented Surefire from ever running.
        ExecutionBatch batch = singleUnitBatch("batch-a", "com.example.NeverCompiledTest");

        DockerClient dockerClient = mock(DockerClient.class);
        stubCreateContainer(dockerClient, CONTAINER_ID);
        stubStartContainer(dockerClient, CONTAINER_ID);
        stubLogStream(dockerClient, CONTAINER_ID, "compilation failure");
        stubWaitContainer(dockerClient, CONTAINER_ID, 1);
        stubRemoveContainer(dockerClient, CONTAINER_ID);

        DockerWorkerAdapter adapter = new DockerWorkerAdapter(dockerClient, "build-runner/worker:test", Runnable::run);
        WorkerPort.WorkerHandle handle = adapter.submit(batch, projectPath, event -> { });
        WorkerResult result = handle.result().get(5, TimeUnit.SECONDS);

        assertFalse(result.isCrashed());
        assertEquals(1, result.testResults().size());
        assertEquals(TestOutcome.FAILED, result.testResults().get(0).outcome());
        assertTrue(result.testResults().get(0).failureDetail().orElseThrow().message().contains("no Surefire report was found"));
    }

    private static void writeSurefireReport(Path projectPath, String className, String xml) throws IOException {
        Path reportDir = projectPath.resolve("target/surefire-reports");
        Files.createDirectories(reportDir);
        Files.writeString(reportDir.resolve("TEST-" + className + ".xml"), xml);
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

    private static CreateContainerCmd stubCreateContainer(DockerClient dockerClient, String containerId) {
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd(anyString())).thenReturn(createCmd);
        CreateContainerResponse response = new CreateContainerResponse();
        response.setId(containerId);
        when(createCmd.exec()).thenReturn(response);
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
