package org.setu.adapter.out.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.BuildImageResultCallback;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Ensures the Docker image a {@link DockerWorkerAdapter} needs is present on
 * the Docker host, building it from a Dockerfile bundled on the classpath if
 * it is not — so a first-time user never has to run a manual
 * {@code docker build} themselves before {@code build-runner} works.
 *
 * <p>Each supported {@code --runner} value has its own bundled build context
 * under the classpath resource directory {@code docker/worker/<runner>/}
 * (currently {@code Dockerfile} and {@code run-tests.sh} for {@code "maven"},
 * see {@code src/main/resources/docker/worker/maven/}), built into an image
 * tagged per {@link #imageTagFor(String, String)}. The bundled {@code
 * Dockerfile} accepts a {@code JAVA_VERSION} build arg selecting its base
 * image's JDK version (see {@link #ensureImageAvailable(String, String)}),
 * so one image is built per (runner, Java version) pair actually needed
 * rather than one per runner. A future runner is expected to bundle the same
 * {@code Dockerfile}/{@code run-tests.sh} shape under its own {@code
 * docker/worker/<runner>/} resource directory; {@link #BUILD_CONTEXT_FILES}
 * would need extending if that shape ever changes.
 *
 * <p>This is deliberately not part of {@link DockerWorkerAdapter} itself:
 * the adapter only ever runs containers from an image it is given: this
 * class is the one place responsible for making sure that image exists
 * before the adapter is even constructed, as a composition-root-level
 * concern.
 */
public final class DockerWorkerImageProvisioner {

    /** Repository every runner's worker image is tagged under; see {@link #imageTagFor(String, String)}. */
    public static final String IMAGE_REPOSITORY = "build-runner/worker";

    /**
     * The Java version used when no version was detected for a project,
     * matching the JDK version the bundled Dockerfile's own {@code
     * JAVA_VERSION} build arg defaults to (see {@code
     * src/main/resources/docker/worker/maven/Dockerfile}) — kept as an
     * explicit constant here rather than relying on the Dockerfile's default
     * being silently applied, so the image tag this class computes (via
     * {@link #imageTagFor(String, String)}) always matches the image the
     * daemon actually builds.
     */
    public static final String DEFAULT_JAVA_VERSION = "21";

    private static final String RESOURCE_ROOT = "docker/worker/";
    private static final List<String> BUILD_CONTEXT_FILES = List.of("Dockerfile", "run-tests.sh");
    private static final String JAVA_VERSION_BUILD_ARG = "JAVA_VERSION";

    private final DockerClient dockerClient;

    public DockerWorkerImageProvisioner(DockerClient dockerClient) {
        this.dockerClient = Objects.requireNonNull(dockerClient, "dockerClient must not be null");
    }

    /**
     * @param runner      the runner whose worker image tag to compute (e.g.
     *                    {@code "maven"})
     * @param javaVersion the Java version the image should be built for
     *                    (e.g. {@code "17"}); use {@link
     *                    #DEFAULT_JAVA_VERSION} when none was detected for
     *                    the project under build
     * @return the image tag {@code runner}'s worker containers should run
     * from, e.g. {@code imageTagFor("maven", "21")} returns {@code
     * "build-runner/worker:maven-21"}
     */
    public static String imageTagFor(String runner, String javaVersion) {
        return IMAGE_REPOSITORY + ":" + runner + "-" + javaVersion;
    }

    /**
     * Builds {@code runner}'s worker image for {@code javaVersion} if it is
     * not already present on the Docker host; otherwise does nothing. Cheap
     * and safe to call on every invocation of the application — checking
     * existence is a single lightweight daemon call, and an already-built
     * image is reused rather than rebuilt.
     *
     * <p>{@code javaVersion} is passed through to the Docker daemon as the
     * bundled Dockerfile's {@code JAVA_VERSION} build arg, so the resulting
     * image is actually built {@code FROM} the matching {@code
     * maven:3.9.9-eclipse-temurin-<javaVersion>} base image, not just tagged
     * as if it were.
     *
     * @param runner      the runner whose bundled build context to use (e.g.
     *                    {@code "maven"})
     * @param javaVersion the Java version to build the image for (e.g.
     *                    {@code "17"}); pass {@link #DEFAULT_JAVA_VERSION}
     *                    when none was detected for the project under build
     * @throws WorkerImageProvisioningException if no build context is
     *                                           bundled for {@code runner},
     *                                           or the Docker daemon
     *                                           rejected the build
     */
    public void ensureImageAvailable(String runner, String javaVersion) {
        Objects.requireNonNull(runner, "runner must not be null");
        Objects.requireNonNull(javaVersion, "javaVersion must not be null");
        String imageTag = imageTagFor(runner, javaVersion);
        if (imageExists(imageTag)) {
            return;
        }
        Path buildContext = extractBuildContext(runner);
        try {
            buildImage(buildContext, imageTag, javaVersion);
        } finally {
            TempDirectoryCleanup.deleteRecursivelyQuietly(buildContext);
        }
    }

    /**
     * Pulls {@code image} from its registry if it is not already present on
     * the Docker host; otherwise does nothing. The counterpart to {@link
     * #ensureImageAvailable(String, String)} for an externally-supplied
     * image (e.g. from a worker catalog config file) rather than this
     * project's own bundled-Dockerfile image: no build context exists for
     * such an image, so making it available means pulling it, not building it.
     *
     * <p>Relies entirely on the Docker daemon's own registry authentication
     * (e.g. an already-completed {@code docker login} on the host); this
     * method does not accept or manage credentials itself.
     *
     * @param image the fully-qualified image (registry/repo:tag) to ensure
     *              is present
     * @throws WorkerImageProvisioningException if the pull fails (image not
     *                                           found, registry unreachable,
     *                                           daemon not authenticated,
     *                                           etc.) or this thread is
     *                                           interrupted while waiting for
     *                                           it to complete
     */
    public void ensurePullableImageAvailable(String image) {
        Objects.requireNonNull(image, "image must not be null");
        if (imageExists(image)) {
            return;
        }
        pullImage(image);
    }

    private void pullImage(String image) {
        try {
            dockerClient.pullImageCmd(image)
                    .exec(new PullImageResultCallback())
                    .awaitCompletion();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WorkerImageProvisioningException("interrupted while pulling worker image '" + image + "'", e);
        } catch (RuntimeException e) {
            throw new WorkerImageProvisioningException("failed to pull worker image '" + image + "': " + e.getMessage(), e);
        }
    }

    private boolean imageExists(String imageTag) {
        try {
            dockerClient.inspectImageCmd(imageTag).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    /**
     * Copies this runner's bundled build-context resources into a fresh temp
     * directory. A real filesystem directory is required here rather than
     * reading resources directly, since {@link DockerClient#buildImageCmd(java.io.File)}
     * needs an actual base directory to send as the build context — resources
     * bundled inside this application's own jar are not addressable as
     * {@link java.io.File}s.
     */
    private Path extractBuildContext(String runner) {
        String resourceDir = RESOURCE_ROOT + runner + "/";
        Path tempDir;
        try {
            tempDir = Files.createTempDirectory("build-runner-worker-image-");
        } catch (IOException e) {
            throw new WorkerImageProvisioningException(
                    "failed to create a temporary build-context directory for runner '" + runner + "'", e);
        }
        try {
            for (String fileName : BUILD_CONTEXT_FILES) {
                copyResource(resourceDir + fileName, tempDir.resolve(fileName));
            }
            return tempDir;
        } catch (IOException e) {
            throw new WorkerImageProvisioningException(
                    "no bundled Docker build context for runner '" + runner + "'", e);
        }
    }

    private void copyResource(String resourcePath, Path target) throws IOException {
        ClassLoader classLoader = DockerWorkerImageProvisioner.class.getClassLoader();
        try (InputStream in = classLoader.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IOException("missing bundled resource: " + resourcePath);
            }
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Runs the build and blocks until a completed image is actually
     * confirmed. Deliberately uses {@link BuildImageResultCallback#awaitImageId()}
     * rather than {@code awaitCompletion()}: the Docker build API streams a
     * failed {@code RUN} step as an ordinary {@code {"error": "..."}} item
     * followed by a normal stream completion, not an HTTP-level error, so
     * {@code awaitCompletion()} returns normally even when the build
     * genuinely failed and produced no image — verified against a live
     * daemon with a deliberately broken Dockerfile. {@code awaitImageId()}
     * inspects that same stream for a build-success indicator and throws if
     * one was never seen, which is the only way this method can tell a
     * failed build from a successful one.
     */
    private void buildImage(Path buildContext, String imageTag, String javaVersion) {
        try {
            dockerClient.buildImageCmd(buildContext.toFile())
                    .withTags(Set.of(imageTag))
                    .withBuildArg(JAVA_VERSION_BUILD_ARG, javaVersion)
                    .exec(new BuildImageResultCallback())
                    .awaitImageId();
        } catch (RuntimeException e) {
            throw new WorkerImageProvisioningException(
                    "failed to build worker image '" + imageTag + "': " + e.getMessage(), e);
        }
    }
}
