package org.setu.adapter.out.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.BuildImageCmd;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.PullImageCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.BuildResponseItem;
import com.github.dockerjava.api.model.PullResponseItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.File;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Exercises {@link DockerWorkerImageProvisioner} entirely against a mocked
 * {@link DockerClient} — no live Docker daemon is required.
 */
class DockerWorkerImageProvisionerTest {

    private static final String IMAGE_TAG = "build-runner/worker:maven-21";

    @Test
    void imageTagForIncludesTheJavaVersion() {
        assertEquals("build-runner/worker:maven-17", DockerWorkerImageProvisioner.imageTagFor("maven", "17"));
    }

    @Test
    void imageTagForUsesTheDefaultJavaVersionConstantWhenAskedFor() {
        assertEquals("build-runner/worker:maven-21",
                DockerWorkerImageProvisioner.imageTagFor("maven", DockerWorkerImageProvisioner.DEFAULT_JAVA_VERSION));
    }

    @Test
    void doesNothingWhenTheImageAlreadyExists() {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectCmd = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd(IMAGE_TAG)).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(mock(InspectImageResponse.class));

        new DockerWorkerImageProvisioner(dockerClient).ensureImageAvailable("maven", "21");

        verify(dockerClient, never()).buildImageCmd(any(File.class));
    }

    @Test
    void buildsTheImageFromBundledResourcesWhenMissingAndCleansUpTheTempBuildContext() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubImageMissing(dockerClient);

        BuildImageCmd buildCmd = mock(BuildImageCmd.class, RETURNS_SELF);
        ArgumentCaptor<File> buildContextCaptor = ArgumentCaptor.forClass(File.class);
        when(dockerClient.buildImageCmd(buildContextCaptor.capture())).thenReturn(buildCmd);

        // Checked from inside the exec() stub, not after ensureImageAvailable()
        // returns: the temp build context is deleted in a finally block before
        // that method returns, so by then it is already gone.
        AtomicBoolean buildContextHadBundledFiles = new AtomicBoolean(false);
        doAnswer(invocation -> {
            File buildContext = buildContextCaptor.getValue();
            buildContextHadBundledFiles.set(
                    new File(buildContext, "Dockerfile").isFile() && new File(buildContext, "run-tests.sh").isFile());
            ResultCallback<BuildResponseItem> callback = invocation.getArgument(0);
            callback.onStart(() -> { });
            callback.onNext(buildSuccessItem());
            callback.onComplete();
            return callback;
        }).when(buildCmd).exec(any());

        new DockerWorkerImageProvisioner(dockerClient).ensureImageAvailable("maven", "21");

        verify(buildCmd).withTags(Set.of(IMAGE_TAG));
        verify(buildCmd).withBuildArg("JAVA_VERSION", "21");
        assertTrue(buildContextHadBundledFiles.get(),
                "Dockerfile and run-tests.sh should have been extracted into the build context before the build");
        assertFalse(buildContextCaptor.getValue().exists(), "temp build context should be deleted after the build");
    }

    @Test
    void buildsTheImageForANonDefaultJavaVersionAndPassesItAsABuildArg() {
        String imageTag = "build-runner/worker:maven-17";
        DockerClient dockerClient = mock(DockerClient.class);
        stubImageMissingFor(dockerClient, imageTag);

        BuildImageCmd buildCmd = mock(BuildImageCmd.class, RETURNS_SELF);
        when(dockerClient.buildImageCmd(any(File.class))).thenReturn(buildCmd);
        doAnswer(invocation -> {
            ResultCallback<BuildResponseItem> callback = invocation.getArgument(0);
            callback.onStart(() -> { });
            callback.onNext(buildSuccessItem());
            callback.onComplete();
            return callback;
        }).when(buildCmd).exec(any());

        new DockerWorkerImageProvisioner(dockerClient).ensureImageAvailable("maven", "17");

        verify(buildCmd).withTags(Set.of(imageTag));
        verify(buildCmd).withBuildArg("JAVA_VERSION", "17");
    }

    @Test
    void wrapsABuildFailureInAWorkerImageProvisioningException() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubImageMissing(dockerClient);

        BuildImageCmd buildCmd = mock(BuildImageCmd.class, RETURNS_SELF);
        when(dockerClient.buildImageCmd(any(File.class))).thenReturn(buildCmd);
        doAnswer(invocation -> {
            ResultCallback<BuildResponseItem> callback = invocation.getArgument(0);
            callback.onStart(() -> { });
            callback.onError(new RuntimeException("no space left on device"));
            return callback;
        }).when(buildCmd).exec(any());

        WorkerImageProvisioningException thrown = assertThrows(WorkerImageProvisioningException.class,
                () -> new DockerWorkerImageProvisioner(dockerClient).ensureImageAvailable("maven", "21"));

        assertTrue(thrown.getMessage().contains("no space left on device"));
    }

    /**
     * Reproduces a real bug found by running a deliberately broken Dockerfile
     * against a live Docker daemon: the build API streams a failed
     * {@code RUN} step as an ordinary {@code {"error": ...}} item followed by
     * a normal stream completion, not an HTTP-level error — so a build that
     * completes without ever indicating success must still be treated as a
     * failure, even though no {@code onError} was ever called.
     */
    @Test
    void wrapsABuildThatCompletesWithoutEverIndicatingSuccess() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubImageMissing(dockerClient);

        BuildImageCmd buildCmd = mock(BuildImageCmd.class, RETURNS_SELF);
        when(dockerClient.buildImageCmd(any(File.class))).thenReturn(buildCmd);
        doAnswer(invocation -> {
            ResultCallback<BuildResponseItem> callback = invocation.getArgument(0);
            callback.onStart(() -> { });
            // No onNext with a success indicator, and no onError either —
            // exactly what a real daemon sends for a failed RUN step.
            callback.onComplete();
            return callback;
        }).when(buildCmd).exec(any());

        assertThrows(WorkerImageProvisioningException.class,
                () -> new DockerWorkerImageProvisioner(dockerClient).ensureImageAvailable("maven", "21"));
    }

    private static BuildResponseItem buildSuccessItem() throws IOException {
        return new ObjectMapper().readValue("{\"stream\":\"Successfully built abc123def456\\n\"}", BuildResponseItem.class);
    }

    @Test
    void throwsForARunnerWithNoBundledBuildContext() {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectCmd = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd("build-runner/worker:gradle-21")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenThrow(new NotFoundException("no such image"));

        assertThrows(WorkerImageProvisioningException.class,
                () -> new DockerWorkerImageProvisioner(dockerClient).ensureImageAvailable("gradle", "21"));
    }

    private static void stubImageMissing(DockerClient dockerClient) {
        stubImageMissingFor(dockerClient, IMAGE_TAG);
    }

    private static final String EXTERNAL_IMAGE = "myharbor.com/java/jdk21-worker:1.0";

    @Test
    void doesNothingAndNeverPullsWhenTheExternalImageAlreadyExists() {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectCmd = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd(EXTERNAL_IMAGE)).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(mock(InspectImageResponse.class));

        new DockerWorkerImageProvisioner(dockerClient).ensurePullableImageAvailable(EXTERNAL_IMAGE);

        verify(dockerClient, never()).pullImageCmd(any());
    }

    @Test
    void pullsTheImageFromItsRegistryWhenMissing() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubImageMissingFor(dockerClient, EXTERNAL_IMAGE);
        PullImageCmd pullCmd = stubPullImage(dockerClient, EXTERNAL_IMAGE);

        new DockerWorkerImageProvisioner(dockerClient).ensurePullableImageAvailable(EXTERNAL_IMAGE);

        verify(pullCmd).exec(any());
    }

    @Test
    void wrapsAPullFailureInAWorkerImageProvisioningException() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubImageMissingFor(dockerClient, EXTERNAL_IMAGE);

        PullImageCmd pullCmd = mock(PullImageCmd.class, RETURNS_SELF);
        when(dockerClient.pullImageCmd(EXTERNAL_IMAGE)).thenReturn(pullCmd);
        doAnswer(invocation -> {
            ResultCallback<PullResponseItem> callback = invocation.getArgument(0);
            callback.onStart(() -> { });
            callback.onError(new RuntimeException("manifest unknown"));
            return callback;
        }).when(pullCmd).exec(any());

        WorkerImageProvisioningException thrown = assertThrows(WorkerImageProvisioningException.class,
                () -> new DockerWorkerImageProvisioner(dockerClient).ensurePullableImageAvailable(EXTERNAL_IMAGE));

        assertTrue(thrown.getMessage().contains("manifest unknown"));
    }

    private static void stubImageMissingFor(DockerClient dockerClient, String image) {
        InspectImageCmd inspectCmd = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd(image)).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenThrow(new NotFoundException("no such image"));
    }

    private static PullImageCmd stubPullImage(DockerClient dockerClient, String image) {
        PullImageCmd pullCmd = mock(PullImageCmd.class, RETURNS_SELF);
        when(dockerClient.pullImageCmd(image)).thenReturn(pullCmd);
        doAnswer(invocation -> {
            ResultCallback<PullResponseItem> callback = invocation.getArgument(0);
            callback.onStart(() -> { });
            callback.onComplete();
            return callback;
        }).when(pullCmd).exec(any());
        return pullCmd;
    }
}
