package org.setu.adapter.out.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import com.github.dockerjava.transport.DockerHttpClient;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.ResourceProfile;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.ports.out.WorkerPort;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link WorkerPort} adapter that runs each {@link ExecutionBatch} inside its
 * own Docker container, using the {@code docker-java} client (httpclient5
 * transport).
 *
 * <p>Once a worker's container exits, turning its exit code (plus each
 * batch class's real Surefire report) into a {@link WorkerResult} is
 * {@link WorkerBatchResultAssembler}'s job, not this class's — see that
 * class's Javadoc for the per-test result granularity this adapter's
 * containers make possible.
 * <p>A container that never got the chance to run any tests at all — the image
 * fails to pull, {@code docker create}/{@code docker start} itself throws, the
 * daemon is unreachable, etc. — is a <b>worker crash</b>
 * ({@link WorkerResult#crashed}), which is distinct from every test in the
 * batch failing: a crash means the batch's outcome is entirely unknown,
 * whereas a non-zero exit means the batch ran and something in it failed.
 * Likewise, a worker stopped early via {@link WorkerPort.WorkerHandle#terminate()}
 * (e.g. because another worker failed and the run is configured to fail fast)
 * is reported as a crash, per {@link WorkerEvent.Failure}'s documented
 * "crashes or is killed" case, never as every test having failed.
 *
 * <p>This adapter itself never pulls or builds the image named by
 * {@link #workerImage}: if it is not present when a container is created,
 * that container creation fails and is reported as a worker crash. Making
 * sure the image already exists before this adapter is even constructed —
 * building it from a bundled Dockerfile on first use — is
 * {@link DockerWorkerImageProvisioner}'s job, a composition-root-level
 * concern kept deliberately separate from running containers.
 *
 * <p><b>Project source access.</b> Every container is created with two bind
 * mounts from the host: {@code projectPath} (as given to {@link #submit}) at
 * {@value #CONTAINER_PROJECT_DIR}, set as the container's working directory,
 * and {@link #DEFAULT_MAVEN_REPOSITORY_DIR} at {@value #CONTAINER_M2_DIR}, so
 * a warm local Maven cache is reused across runs instead of every container
 * re-downloading its dependencies. The image named by {@link #workerImage}
 * is expected to run whatever it is given on its command line (the batch's
 * {@link TestUnit#qualifiedName()} tokens, see {@link #buildCommand}) against
 * the project mounted at {@value #CONTAINER_PROJECT_DIR}; this adapter itself
 * never inspects the project's build tool or invokes it directly, only the
 * worker image does.
 *
 * <p><b>Capacity pre-flight.</b> {@link #describeAvailableCapacity()} and
 * {@link #describePerWorkerCost()} let a caller estimate how many workers the
 * Docker host can support before any are started; {@link #createContainer}
 * then enforces the exact same per-worker cost as a hard CPU/memory ceiling
 * on every container it creates, so the estimate is never just advisory.
 *
 * <p>Every method here depends only on {@link WorkerPort} and the core
 * domain/event types plus {@code docker-java}; it has no dependency on any
 * other output port or adapter (Maven discovery, console rendering, etc).
 *
 * <p>{@link #submit} never blocks: it mints a {@link WorkerId}, returns a
 * {@link DockerContainerWorkerHandle} immediately, and performs every actual
 * Docker interaction (container creation, start, live log streaming, waiting
 * for exit, and cleanup) on {@link #executor}.
 */
public final class DockerWorkerAdapter implements WorkerPort {

    /** Default worker image used when no image is supplied explicitly. */
    public static final String DEFAULT_WORKER_IMAGE = "build-runner/worker:latest";

    /**
     * Host directory bind-mounted into every container at {@value #CONTAINER_M2_DIR},
     * so containers share the invoking user's local Maven repository cache
     * instead of each starting cold. Matches the conventional {@code ~/.m2}
     * location Maven itself uses on the host.
     */
    public static final Path DEFAULT_MAVEN_REPOSITORY_DIR = Path.of(System.getProperty("user.home"), ".m2");

    /** Path inside the container that {@code projectPath} is bind-mounted to, and the container's working directory. */
    static final String CONTAINER_PROJECT_DIR = "/workspace/project";

    /** Path inside the container that {@link #DEFAULT_MAVEN_REPOSITORY_DIR} is bind-mounted to. */
    static final String CONTAINER_M2_DIR = "/root/.m2";

    /**
     * Label a worker image may declare on itself to report the number of CPU
     * cores {@link #describePerWorkerCost()} should attribute to it. Read via
     * {@code docker inspect}; see {@code src/main/resources/docker/worker/maven/Dockerfile}
     * for where this project's own bundled image sets it.
     */
    public static final String LABEL_CPU_CORES = "org.setu.worker.cpu-cores";

    /**
     * Label a worker image may declare on itself to report its memory
     * footprint in megabytes, for {@link #describePerWorkerCost()}. See
     * {@link #LABEL_CPU_CORES}.
     */
    public static final String LABEL_MEMORY_MB = "org.setu.worker.memory-mb";

    /**
     * Fallback CPU-core cost assumed when the worker image declares no
     * {@value #LABEL_CPU_CORES} label (or it is unparseable) — e.g. a custom
     * or user-supplied image with no labels at all.
     *
     * <p><b>Must be kept equal to</b> the {@code org.setu.worker.cpu-cores}
     * {@code LABEL} value in {@code src/main/resources/docker/worker/maven/Dockerfile},
     * so behavior is identical whether or not this project's own bundled
     * image's labels happen to be present. If either value changes, update
     * the other.
     */
    public static final int DEFAULT_PER_WORKER_CPU_CORES = 1;

    /**
     * Fallback memory cost, in megabytes, assumed when the worker image
     * declares no {@value #LABEL_MEMORY_MB} label (or it is unparseable).
     *
     * <p><b>Must be kept equal to</b> the {@code org.setu.worker.memory-mb}
     * {@code LABEL} value in {@code src/main/resources/docker/worker/maven/Dockerfile}
     * — see {@link #DEFAULT_PER_WORKER_CPU_CORES}.
     */
    public static final long DEFAULT_PER_WORKER_MEMORY_MB = 1024L;

    private static final long BYTES_PER_MEGABYTE = 1024L * 1024L;
    private static final long NANO_CPUS_PER_CORE = 1_000_000_000L;

    private static final String WORKER_ID_PREFIX = "docker-worker-";
    private static final String CONTAINER_NAME_PREFIX = "build-runner-";
    private static final Duration LOG_STREAM_DRAIN_TIMEOUT = Duration.ofSeconds(5);

    private final DockerClient dockerClient;
    private final String workerImage;
    private final Executor executor;
    private final ResourceProfile explicitCost;
    private final AtomicLong workerSequence = new AtomicLong();

    /**
     * Lazily computed, then cached for the lifetime of this adapter instance:
     * the worker image's declared cost does not change mid-run, and
     * {@link #createContainer} must enforce exactly the same values
     * {@link #describePerWorkerCost()} reports, so both read from this one
     * cache rather than re-inspecting the image on every container creation.
     */
    private final AtomicReference<ResourceProfile> perWorkerCostCache = new AtomicReference<>();

    /**
     * Creates an adapter using {@link #DEFAULT_WORKER_IMAGE} and an internally
     * managed executor.
     *
     * @param dockerClient the Docker client used to talk to the daemon;
     *                      injected rather than constructed here so tests can
     *                      supply a mock and callers can supply a client
     *                      configured however they need (TLS, remote host,
     *                      etc.) — see {@link #createDefaultDockerClient()}
     *                      for a ready-made one using the httpclient5
     *                      transport
     */
    public DockerWorkerAdapter(DockerClient dockerClient) {
        this(dockerClient, DEFAULT_WORKER_IMAGE);
    }

    /**
     * Creates an adapter using an internally managed executor.
     *
     * @param dockerClient the Docker client used to talk to the daemon
     * @param workerImage  the image (and tag) each worker container is
     *                      created from; must already exist on the Docker
     *                      host, see this class's Javadoc
     */
    public DockerWorkerAdapter(DockerClient dockerClient, String workerImage) {
        this(dockerClient, workerImage, Executors.newCachedThreadPool(daemonThreadFactory()));
    }

    /**
     * Creates an adapter using an internally managed executor, with an
     * explicit per-worker resource cost rather than one derived from the
     * image's Docker labels.
     *
     * @param dockerClient the Docker client used to talk to the daemon
     * @param workerImage  the image (and tag) each worker container is
     *                      created from; must already exist on the Docker
     *                      host, see this class's Javadoc
     * @param explicitCost the per-worker resource cost to report from {@link
     *                      #describePerWorkerCost()} and enforce on every
     *                      created container, in place of inspecting {@code
     *                      workerImage}'s Docker labels — e.g. as supplied by
     *                      a worker catalog config file; must not be {@code
     *                      null}, see the 3-arg constructor if a {@code null}
     *                      (label-derived) cost is wanted alongside an
     *                      explicit executor
     */
    public DockerWorkerAdapter(DockerClient dockerClient, String workerImage, ResourceProfile explicitCost) {
        this(dockerClient, workerImage, Executors.newCachedThreadPool(daemonThreadFactory()), explicitCost);
    }

    /**
     * Creates an adapter with every infrastructure dependency injected,
     * deriving per-worker resource cost from {@code workerImage}'s Docker
     * labels (see {@link #describePerWorkerCost()}).
     *
     * @param dockerClient the Docker client used to talk to the daemon
     * @param workerImage  the image (and tag) each worker container is
     *                      created from; must already exist on the Docker
     *                      host, see this class's Javadoc
     * @param executor     runs the asynchronous per-worker container
     *                      lifecycle (create, start, stream, wait, clean up)
     *                      so that {@link #submit} itself never blocks
     */
    public DockerWorkerAdapter(DockerClient dockerClient, String workerImage, Executor executor) {
        this(dockerClient, workerImage, executor, null);
    }

    /**
     * Creates an adapter with every infrastructure dependency injected,
     * including an optional explicit per-worker resource cost.
     *
     * @param dockerClient the Docker client used to talk to the daemon
     * @param workerImage  the image (and tag) each worker container is
     *                      created from; must already exist on the Docker
     *                      host, see this class's Javadoc
     * @param executor     runs the asynchronous per-worker container
     *                      lifecycle (create, start, stream, wait, clean up)
     *                      so that {@link #submit} itself never blocks
     * @param explicitCost the per-worker resource cost to use instead of
     *                      inspecting {@code workerImage}'s Docker labels, or
     *                      {@code null} to derive it from those labels as
     *                      before, see {@link #describePerWorkerCost()}
     */
    public DockerWorkerAdapter(DockerClient dockerClient, String workerImage, Executor executor, ResourceProfile explicitCost) {
        this.dockerClient = Objects.requireNonNull(dockerClient, "dockerClient must not be null");
        this.workerImage = requireNonBlank(workerImage, "workerImage");
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
        this.explicitCost = explicitCost;
    }

    /**
     * Builds a {@link DockerClient} configured the way this project depends
     * on it: the httpclient5 transport, talking to the Docker host resolved
     * from the standard {@code DOCKER_HOST}/environment configuration. A
     * convenience for composition roots that don't need any customization
     * beyond that; anything else should construct its own {@link DockerClient}
     * and pass it to a constructor above.
     */
    public static DockerClient createDefaultDockerClient() {
        DefaultDockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder().build();
        DockerHttpClient httpClient = new ApacheDockerHttpClient.Builder()
                .dockerHost(config.getDockerHost())
                .sslConfig(config.getSSLConfig())
                .build();
        return DockerClientImpl.getInstance(config, httpClient);
    }

    /**
     * Reports whatever the Docker daemon itself considers available, via a
     * single {@code docker info} call — deliberately not a host-OS syscall,
     * since on Windows/macOS Docker Desktop runs the daemon inside a
     * resource-capped VM that differs from the physical host, and the daemon
     * is the source of truth for what it can actually give to containers.
     *
     * @throws IllegalStateException if the daemon's {@code docker info}
     *                                 response omits NCPU or MemTotal (both
     *                                 are nullable in {@code docker-java}'s
     *                                 model); this is a legitimate, if rare,
     *                                 daemon/environment condition rather
     *                                 than a bug in this adapter, so it is
     *                                 reported as a clear pre-flight failure
     *                                 instead of a raw {@code NullPointerException}
     */
    @Override
    public ResourceProfile describeAvailableCapacity() {
        Info info = dockerClient.infoCmd().exec();
        Integer ncpu = info.getNCPU();
        Long memTotal = info.getMemTotal();
        if (ncpu == null || memTotal == null) {
            throw new IllegalStateException(
                    "Docker daemon did not report CPU/memory capacity (docker info returned null NCPU or MemTotal)"
                            + " — cannot verify --max-workers against host capacity");
        }
        return new ResourceProfile(ncpu, memTotal);
    }

    /**
     * If an explicit cost was supplied at construction (see the {@code
     * explicitCost} constructor parameters), returns it directly without
     * ever inspecting {@link #workerImage} — e.g. a worker catalog config
     * file's {@code cpu_cores}/{@code memory} take precedence over whatever
     * the image itself declares. Otherwise reads {@link #LABEL_CPU_CORES}/
     * {@link #LABEL_MEMORY_MB} off {@link #workerImage} via {@code docker
     * inspect}, falling back to {@link #DEFAULT_PER_WORKER_CPU_CORES}/
     * {@link #DEFAULT_PER_WORKER_MEMORY_MB} for whichever of the two labels
     * is missing or unparseable (including when the image declares no
     * labels at all). The label-derived path is computed once and cached —
     * see {@link #perWorkerCostCache}; an explicit cost is already fixed, so
     * it is never cached.
     */
    @Override
    public ResourceProfile describePerWorkerCost() {
        if (explicitCost != null) {
            return explicitCost;
        }
        ResourceProfile cached = perWorkerCostCache.get();
        if (cached != null) {
            return cached;
        }
        ResourceProfile computed = computePerWorkerCost();
        // A benign race: if two callers compute concurrently before either
        // publishes, both derive the same value from the same (immutable,
        // already-built) image, so losing the compareAndSet race just means
        // discarding a redundant but identical computation.
        perWorkerCostCache.compareAndSet(null, computed);
        return perWorkerCostCache.get();
    }

    private ResourceProfile computePerWorkerCost() {
        InspectImageResponse response = dockerClient.inspectImageCmd(workerImage).exec();
        Map<String, String> labels = labelsOf(response);
        Integer cpuCores = parsePositiveInt(labels.get(LABEL_CPU_CORES));
        Long memoryMb = parsePositiveLong(labels.get(LABEL_MEMORY_MB));
        int resolvedCpuCores = cpuCores != null ? cpuCores : DEFAULT_PER_WORKER_CPU_CORES;
        long resolvedMemoryMb = memoryMb != null ? memoryMb : DEFAULT_PER_WORKER_MEMORY_MB;
        return new ResourceProfile(resolvedCpuCores, resolvedMemoryMb * BYTES_PER_MEGABYTE);
    }

    private static Map<String, String> labelsOf(InspectImageResponse response) {
        ContainerConfig config = response.getConfig();
        if (config == null || config.getLabels() == null) {
            return Map.of();
        }
        return config.getLabels();
    }

    private static Integer parsePositiveInt(String value) {
        if (value == null) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed >= 1 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long parsePositiveLong(String value) {
        if (value == null) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed >= 1 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public WorkerHandle submit(ExecutionBatch batch, Path projectPath, WorkerEventListener listener) {
        Objects.requireNonNull(batch, "batch must not be null");
        Objects.requireNonNull(projectPath, "projectPath must not be null");
        Objects.requireNonNull(listener, "listener must not be null");

        WorkerId workerId = new WorkerId(WORKER_ID_PREFIX + workerSequence.incrementAndGet());
        DockerContainerWorkerHandle handle = new DockerContainerWorkerHandle(dockerClient, workerId, batch.id());
        Instant submittedAt = Instant.now();

        CompletableFuture
                .supplyAsync(() -> runWorker(workerId, batch, projectPath, listener, handle), executor)
                .whenComplete((result, error) -> completeHandle(handle, workerId, batch, listener, submittedAt, result, error));

        return handle;
    }

    /**
     * Runs the full lifecycle of one worker's container to completion,
     * always returning a {@link WorkerResult} rather than throwing — every
     * failure mode reachable from here (bad image, unreachable daemon,
     * container crash mid-run) is caught and translated into
     * {@link WorkerResult#crashed}. Executes entirely on {@link #executor}.
     */
    private WorkerResult runWorker(
            WorkerId workerId, ExecutionBatch batch, Path projectPath, WorkerEventListener listener,
            DockerContainerWorkerHandle handle
    ) {
        Instant startedAt = Instant.now();
        String containerId = null;
        String logTail;
        DockerWorkerLogCallback logCallback = null;
        WorkerResult result;
        try {
            containerId = createContainer(workerId, batch, projectPath);
            handle.containerCreated(containerId);

            dockerClient.startContainerCmd(containerId).exec();
            WorkerEventListeners.safeEmit(listener, new WorkerEvent.Started(workerId, Instant.now(), batch.id()));

            logCallback = attachLogStream(containerId, workerId, listener);
            int exitCode = dockerClient.waitContainerCmd(containerId)
                    .exec(new WaitContainerResultCallback())
                    .awaitStatusCode();
            drainLogStream(logCallback);
            logTail = logCallback.tailAsText();

            Duration duration = Duration.between(startedAt, Instant.now());
            result = WorkerBatchResultAssembler.buildResult(
                    workerId, batch, projectPath, exitCode, duration, logTail, handle.wasTerminationRequested());
        } catch (Exception e) {
            Duration duration = Duration.between(startedAt, Instant.now());
            result = WorkerResult.crashed(workerId, batch.id(), List.of(), duration, toFailureDetail(e));
        } finally {
            // Must run on every path, including an exception thrown between
            // attaching the log stream and observing the container's exit
            // (e.g. waitContainerCmd itself throwing) — otherwise the live
            // async log subscription is left open and undrained indefinitely.
            closeQuietly(logCallback);
        }
        cleanupContainer(containerId);
        WorkerEventListeners.safeEmit(listener, new WorkerEvent.Finished(workerId, Instant.now(), result));
        return result;
    }

    /**
     * Defensive fallback required by {@link WorkerPort.WorkerHandle}'s
     * contract: {@link #runWorker} is expected to always return normally
     * (it catches every failure it can reach into a crashed
     * {@link WorkerResult}), so {@code error} being non-null here should be
     * rare — e.g. an {@link Error} escaping, or the executor itself failing
     * to run the task. Even then, {@link WorkerHandle#result()} must
     * complete with a value rather than exceptionally, so this still
     * synthesizes a crashed result instead of propagating the failure.
     */
    private void completeHandle(
            DockerContainerWorkerHandle handle, WorkerId workerId, ExecutionBatch batch,
            WorkerEventListener listener, Instant submittedAt, WorkerResult result, Throwable error
    ) {
        if (error == null) {
            handle.result().complete(result);
            return;
        }
        Throwable cause = error instanceof CompletionException && error.getCause() != null
                ? error.getCause()
                : error;
        Duration duration = Duration.between(submittedAt, Instant.now());
        WorkerResult crashed = WorkerResult.crashed(workerId, batch.id(), List.of(), duration, toFailureDetail(cause));
        // Complete the future before emitting the Finished event, not after:
        // WorkerHandle#result()'s contract requires it to always complete
        // with a value, and a listener throwing something broader than a
        // RuntimeException here (safeEmit only swallows RuntimeException)
        // must not be able to leave result() permanently incomplete.
        handle.result().complete(crashed);
        WorkerEventListeners.safeEmit(listener, new WorkerEvent.Finished(workerId, Instant.now(), crashed));
    }

    /**
     * Creates (but does not start) the container backing {@code workerId},
     * bind-mounting {@code projectPath} and the local Maven repository cache
     * so the worker image's entrypoint has both the project's source and a
     * warm dependency cache to run against — see this class's Javadoc on
     * "Project source access". Also caps the container's CPU and memory to
     * exactly {@link #describePerWorkerCost()}'s values, so a runaway worker
     * cannot consume unbounded host resources and the pre-flight capacity
     * estimate stays true rather than merely advisory.
     */
    private String createContainer(WorkerId workerId, ExecutionBatch batch, Path projectPath) {
        ResourceProfile perWorkerCost = describePerWorkerCost();
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withBinds(
                        new Bind(projectPath.toAbsolutePath().normalize().toString(), new Volume(CONTAINER_PROJECT_DIR)),
                        new Bind(DEFAULT_MAVEN_REPOSITORY_DIR.toString(), new Volume(CONTAINER_M2_DIR)))
                .withNanoCPUs(perWorkerCost.cpuCores() * NANO_CPUS_PER_CORE)
                .withMemory(perWorkerCost.memoryBytes());
        CreateContainerResponse response = dockerClient.createContainerCmd(workerImage)
                .withName(CONTAINER_NAME_PREFIX + workerId.value())
                .withCmd(buildCommand(batch))
                .withWorkingDir(CONTAINER_PROJECT_DIR)
                .withHostConfig(hostConfig)
                .exec();
        return response.getId();
    }

    /**
     * Builds the container's command as discrete argument tokens — one per
     * {@link TestUnit#qualifiedName()} in the batch — via docker-java's
     * structured {@code withCmd(List)} API. Test class/method names are
     * never concatenated into a single shell string: even though they
     * originate from this project's own internal discovery rather than
     * untrusted external input, passing them as separate tokens avoids any
     * command-injection surface entirely. Interpreting these tokens (e.g.
     * invoking a specific test runner with them) is the worker image's own
     * contract, not something this adapter assumes.
     */
    private static List<String> buildCommand(ExecutionBatch batch) {
        return batch.testUnits().stream()
                .map(TestUnit::qualifiedName)
                .toList();
    }

    private DockerWorkerLogCallback attachLogStream(String containerId, WorkerId workerId, WorkerEventListener listener) {
        DockerWorkerLogCallback callback = new DockerWorkerLogCallback(workerId, listener);
        dockerClient.logContainerCmd(containerId)
                .withStdOut(true)
                .withStdErr(true)
                .withFollowStream(true)
                .withTailAll()
                .exec(callback);
        return callback;
    }

    /**
     * Waits briefly for the log stream to fully drain after the container is
     * known to have exited, so that {@link DockerWorkerLogCallback#tailAsText()}
     * reflects the container's complete output before it is attached to a
     * {@link FailureDetail}, then flushes any final line left with no
     * trailing newline.
     */
    private static void drainLogStream(DockerWorkerLogCallback logCallback) {
        boolean streamGenuinelyCompleted = false;
        try {
            streamGenuinelyCompleted = logCallback.awaitCompletion(LOG_STREAM_DRAIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            // Only treat buffered content as a complete final line once the
            // stream has actually signaled completion. If awaitCompletion
            // timed out, the callback may still be receiving frames for a
            // line that hasn't ended yet; flushing now would fabricate a
            // line boundary that doesn't exist and could split/duplicate it.
            if (streamGenuinelyCompleted) {
                logCallback.flushRemaining();
            }
        }
    }

    /**
     * Closes the log-stream callback's underlying subscription, if one was
     * ever attached. Must be called on every path out of {@link #runWorker},
     * including one where an exception was thrown before the stream was
     * ever drained, so a live async log subscription against the daemon is
     * never left open.
     */
    private static void closeQuietly(DockerWorkerLogCallback logCallback) {
        if (logCallback == null) {
            return;
        }
        try {
            logCallback.close();
        } catch (IOException e) {
            // Best-effort cleanup only; does not affect the already-computed WorkerResult.
        }
    }

    /**
     * Best-effort container removal, run after the worker's result has
     * already been determined. {@code withForce(true)} means this also kills
     * the container first if it is somehow still running (it ordinarily
     * is not, since this only runs after {@code waitContainerCmd} has already
     * observed the container exit, or after the crash/exception path above).
     * A failure here (already removed, daemon briefly unreachable) never
     * changes the already-computed {@link WorkerResult}; it is swallowed
     * rather than surfaced.
     */
    private void cleanupContainer(String containerId) {
        if (containerId == null) {
            return;
        }
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).withRemoveVolumes(true).exec();
        } catch (RuntimeException e) {
            // Best-effort cleanup only; does not affect the WorkerResult
            // already computed by the caller.
        }
    }

    private static FailureDetail toFailureDetail(Throwable failure) {
        String message = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getName();
        return new FailureDetail(failure.getClass().getName(), message, stackTraceOf(failure));
    }

    private static String stackTraceOf(Throwable failure) {
        StringWriter buffer = new StringWriter();
        failure.printStackTrace(new PrintWriter(buffer));
        return buffer.toString();
    }

    private static ThreadFactory daemonThreadFactory() {
        AtomicLong threadSequence = new AtomicLong();
        return runnable -> {
            Thread thread = new Thread(runnable, "docker-worker-adapter-" + threadSequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be null or blank");
        }
        return value;
    }
}
