package org.setu.adapter.out.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import com.github.dockerjava.transport.DockerHttpClient;
import org.setu.core.domain.CoverageReportReference;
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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * <p><b>Project source access.</b> Every container is created with three bind
 * mounts from the host: {@code projectPath} (as given to {@link #submit}) at
 * {@value #CONTAINER_PROJECT_DIR}, set as the container's working directory
 * and mounted <b>read-only</b> since nothing legitimate needs to write
 * outside {@code target/}; a fresh, per-worker host temp directory at
 * {@code <CONTAINER_PROJECT_DIR>/target}, mounted read-write so each worker's
 * Maven build state (compiled classes, annotation-processor output, Surefire
 * reports, etc.) is completely isolated from every other concurrently-running
 * worker — see {@link #runWorker} and {@link #createContainer}; and
 * {@link #DEFAULT_MAVEN_REPOSITORY_DIR} at {@value #CONTAINER_M2_DIR}, also
 * mounted <b>read-only</b>, so a warm local Maven cache is reused across runs
 * instead of every container re-downloading its dependencies, without any
 * container being able to write into (and therefore poison, for every future
 * host build, containerized or not) the invoking user's real Maven cache.
 * Before this per-worker {@code target/} isolation existed, every container
 * shared the same host {@code target/} directory (via a single read-write
 * bind of {@code projectPath}), so two workers' concurrent {@code mvn test}
 * processes could race on the same build output — e.g. one worker
 * regenerating {@code target/generated-test-sources} at the exact moment
 * another worker's {@code testCompile} expected it to still be there —
 * corrupting otherwise-unrelated workers' results. The image named by
 * {@link #workerImage} is expected to run whatever it is given on its command
 * line (the batch's {@link TestUnit#qualifiedName()} tokens, see
 * {@link #buildCommand}) against the project mounted at
 * {@value #CONTAINER_PROJECT_DIR}; this adapter itself never inspects the
 * project's build tool or invokes it directly, only the worker image does.
 *
 * <p><b>The host project's {@code target/} directory is pre-created, not
 * assumed to exist.</b> {@link #createContainer} layers the per-worker,
 * read-write {@code target/} bind on top of the read-only {@code projectPath}
 * bind above; Docker/runc can only create that nested mountpoint if it
 * already exists inside the read-only parent, so on a fresh checkout or right
 * after {@code mvn clean} (no {@code target/} directory at all) container
 * creation would otherwise fail for every worker. {@link
 * #ensureHostProjectTargetDirExists} creates an empty {@code target/} on the
 * host first if it is missing — its contents are irrelevant, since the
 * per-worker read-write bind fully occludes it inside the container.
 *
 * <p><b>Per-container resource ceilings.</b> Besides the CPU/memory ceiling
 * described below, every container also gets a hard {@code
 * HostConfig#withPidsLimit} (see {@link #MAX_PIDS_PER_WORKER}), so a
 * fork-bomb-style test or malicious dependency cannot exhaust the Docker
 * daemon's host-wide process table — CPU/memory caps alone do not bound
 * process count. Every container is also created with {@code
 * HostConfig#withNetworkMode} set to {@value #NETWORK_MODE_NONE} (see {@link
 * #NETWORK_MODE_NONE}), so no worker has any outbound network access — a
 * malicious test or compromised dependency cannot exfiltrate the read-only
 * {@code ~/.m2} mount's credentials, or anything else, off the host. {@link
 * #runWorker} additionally bounds how long it will wait
 * for a container to exit (see {@link #WORKER_EXECUTION_TIMEOUT}); a worker
 * that exceeds it is reported as a crashed {@link WorkerResult} and its
 * container is force-killed by the same unconditional {@link
 * #cleanupContainer} call every other worker's container goes through.
 *
 * <p><b>Crash-path cleanup on abnormal JVM termination.</b> A container id
 * and per-worker temp directory are recorded (see {@link #activeContainerIds}/
 * {@link #activeTempDirs}) as soon as each is created, and a JVM shutdown
 * hook registered in the constructor force-removes/deletes whatever is still
 * tracked at JVM exit — so a run interrupted by a genuine, JVM-observable
 * termination request (Ctrl-C at an interactive console, or {@code SIGTERM}
 * on Linux/macOS, both of which the JVM converts into a normal shutdown
 * sequence that runs registered hooks) does not leak a container or
 * bind-mounted temp directory with no reclamation path.
 *
 * <p><b>This cannot help against a hard kill</b> — {@code SIGKILL} on
 * Linux/macOS, or the {@code TerminateProcess} Win32 API on Windows — because
 * the OS tears the process down without giving the JVM any chance to run
 * code at all; no shutdown hook can ever observe or react to it, on any
 * platform. This is not a theoretical caveat: on Windows specifically, a
 * plain console JVM process (no window handle) can, in practice, *only* be
 * torn down this way — {@code taskkill} without {@code /F} against such a
 * process fails outright with "This process can only be terminated
 * forcefully (with /F option)" (verified directly against this adapter's own
 * shutdown hook: {@code taskkill /F}, {@code Stop-Process -Force}, and Task
 * Manager's "End task" are all {@code TerminateProcess} under the hood, and
 * none of them ran the hook in testing, while the graceful, no-{@code /F}
 * path simply refused to proceed). So an externally-initiated "kill the
 * build-runner process" on Windows is overwhelmingly likely to be exactly
 * this unobservable case, and containers/temp dirs left behind by it are an
 * inherent JVM/OS limitation, not a bug in {@link #forceCleanupTrackedResources}
 * or in when {@link #activeContainerIds}/{@link #activeTempDirs} get
 * populated. A separate, narrower residual risk exists even on the genuine
 * Ctrl-C/{@code SIGTERM} path this hook does handle: the hook runs on its own
 * thread concurrently with whatever worker threads {@link #executor} still
 * has in flight (shutdown does not wait for other threads, daemon or not,
 * to finish before running hooks), so it is possible for {@link
 * #forceCleanupTrackedResources} to force-remove a container or delete a temp
 * directory while that worker's own thread is still reading Surefire/JaCoCo
 * files out of it. Left as a known, accepted gap rather than fixed here:
 * closing it would mean tracking and awaiting in-flight worker threads from
 * the hook, which is a materially bigger change than a targeted fix to this
 * already best-effort cleanup path.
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
 *
 * <p><b>Assumes one adapter instance per JVM run.</b> {@link #coverageClassesDirReset}
 * (an instance field) is only a correct "reset the canonical coverage classes
 * directory exactly once per run" guard because a composition root (see
 * {@code Main#buildUseCase}) constructs exactly one {@code DockerWorkerAdapter}
 * per CLI invocation — see that field's own Javadoc, and {@link
 * CoverageArtifactStaging}'s matching note on its {@code static}
 * {@code CLASSES_STAGING_LOCK}. A future refactor that reused one adapter
 * instance across multiple runs, or ran two instances concurrently against
 * the same project, would silently break this invariant.
 */
public final class DockerWorkerAdapter implements WorkerPort {

    /** Default worker image used when no image is supplied explicitly. */
    public static final String DEFAULT_WORKER_IMAGE = "build-runner/worker:latest";

    /**
     * Host directory bind-mounted <b>read-only</b> into every container at
     * {@value #CONTAINER_M2_DIR}, so containers share the invoking user's
     * local Maven repository cache instead of each starting cold. Matches the
     * conventional {@code ~/.m2} location Maven itself uses on the host.
     *
     * <p>Read-only, deliberately: this is the user's real, shared Maven
     * cache, not an isolated per-run copy. A worker container that could
     * write into it could fill the host disk, exfiltrate credentials from
     * {@code settings.xml}, or plant a poisoned artifact that a future,
     * non-containerized build on the same host/user would later resolve and
     * execute outside any sandbox.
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
    public static final int DEFAULT_PER_WORKER_CPU_CORES = 2;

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

    /**
     * Hard ceiling on the number of processes/threads a single worker
     * container's PID namespace may hold, enforced via {@code
     * HostConfig#withPidsLimit} in {@link #createContainer}. Bounds a
     * fork-bomb-style test or malicious dependency from exhausting the
     * Docker daemon's host-wide process table — the CPU/memory ceiling
     * enforced alongside it does not itself bound process count. Set well
     * above what a legitimate multi-threaded Surefire/JVM test run needs
     * (JVM threads, Maven's own process, any forked test JVMs) while still
     * being a finite, hard ceiling rather than no ceiling at all.
     */
    private static final long MAX_PIDS_PER_WORKER = 512L;

    /**
     * {@code HostConfig#withNetworkMode} value applied to every worker
     * container, disabling all networking (no interface beyond loopback, no
     * DNS resolution) — see {@link #createContainer}. A normal {@code mvn
     * test} run has no legitimate need for network access once dependencies
     * are already resolved into the read-only {@link #DEFAULT_MAVEN_REPOSITORY_DIR}
     * bind mount, and this adapter's worker image is already invoked with
     * {@code --offline} (see {@code run-tests.sh}), confirming network access
     * is not expected during test execution. Without this, containers default
     * to Docker's {@code bridge} network mode — unrestricted outbound egress
     * and working DNS — which would let a malicious test or compromised
     * dependency read the (read-only, but still world-readable inside the
     * container) {@code ~/.m2/settings.xml} and exfiltrate any repository
     * credentials it holds over the network with a single {@code curl}/{@code
     * wget} call. If a future worker catalog entry genuinely needs network
     * access (e.g. integration tests hitting a local service), that should be
     * a per-catalog-entry opt-in rather than a change to this default —
     * tracked as a follow-up, not implemented here.
     */
    private static final String NETWORK_MODE_NONE = "none";

    /**
     * Hard wall-clock ceiling on a single worker's container run, from start
     * to observed exit (see {@link #runWorker}). Guards against a hung or
     * infinite-looping test holding its CPU/memory slice indefinitely and
     * starving the rest of the run. On expiry, {@code
     * WaitContainerResultCallback#awaitStatusCode(long, TimeUnit)} itself
     * throws, which {@link #runWorker}'s catch-all turns into a crashed
     * {@link WorkerResult}; the still-running container is then force-killed
     * and removed by the unconditional {@link #cleanupContainer} call that
     * always runs afterward, exactly as for every other crash path.
     */
    private static final Duration WORKER_EXECUTION_TIMEOUT = Duration.ofMinutes(30);

    private final DockerClient dockerClient;
    private final String workerImage;
    private final Executor executor;
    private final ResourceProfile explicitCost;
    private final AtomicLong workerSequence = new AtomicLong();

    /**
     * Ids of containers currently created/running for this adapter's run,
     * added by {@link #runWorker} as soon as {@link #createContainer}
     * returns (mirroring how {@link DockerContainerWorkerHandle} itself
     * tracks a container id before creation can fail) and removed once that
     * worker's normal {@link #cleanupContainer} call has run. Consulted only
     * by the JVM shutdown hook registered in the constructor, so a container
     * still tracked here at JVM exit — because the run was interrupted before
     * its own normal cleanup path got a chance to run — gets force-removed
     * rather than leaked.
     */
    private final Set<String> activeContainerIds = ConcurrentHashMap.newKeySet();

    /**
     * Per-worker host temp directories currently in use for this adapter's
     * run (see {@link #createWorkerTargetDir}), tracked and cleaned up the
     * same way as {@link #activeContainerIds}, for the same reason.
     */
    private final Set<Path> activeTempDirs = ConcurrentHashMap.newKeySet();

    /**
     * Lazily computed, then cached for the lifetime of this adapter instance:
     * the worker image's declared cost does not change mid-run, and
     * {@link #createContainer} must enforce exactly the same values
     * {@link #describePerWorkerCost()} reports, so both read from this one
     * cache rather than re-inspecting the image on every container creation.
     */
    private final AtomicReference<ResourceProfile> perWorkerCostCache = new AtomicReference<>();

    /**
     * Guards {@link #resetCoverageClassesDirectoryOnce}: {@code true} once
     * the canonical coverage classes directory has been reset for this
     * adapter instance's run. A composition root (see {@code Main
     * #buildUseCase}) constructs a fresh {@link DockerWorkerAdapter} once per
     * CLI invocation, so "once per adapter instance" is exactly "once per
     * run" — see that method's Javadoc for why this reset must happen at
     * all.
     */
    private final AtomicBoolean coverageClassesDirReset = new AtomicBoolean(false);

    /**
     * Serializes the check-and-reset in {@link #resetCoverageClassesDirectoryOnce}
     * so that, of however many workers race to be first, exactly one
     * actually performs the deletion and every other worker's call blocks
     * until that deletion has completed — never merely "eventually true"
     * (a plain {@code compareAndSet} without also blocking concurrent
     * callers would let a fast second worker stage its own classes before
     * the winning worker's delete had actually run, deleting what it just
     * staged).
     */
    private final Object coverageClassesDirResetLock = new Object();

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
        // Best-effort net against leaking containers/temp dirs if the JVM is
        // interrupted (Ctrl-C/SIGTERM) mid-run — see activeContainerIds/
        // activeTempDirs and forceCleanupTrackedResources. Cannot help
        // against a hard kill (SIGKILL/the OOM-killer on Linux/macOS,
        // TerminateProcess on Windows — e.g. `taskkill /F`, `Stop-Process
        // -Force`, Task Manager's "End task"), which no JVM shutdown hook can
        // ever observe on any platform — see this class's Javadoc.
        Runtime.getRuntime().addShutdownHook(new Thread(
                this::forceCleanupTrackedResources, "docker-worker-adapter-shutdown-cleanup"));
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
                .whenComplete((result, error) -> completeHandle(handle, workerId, batch, projectPath, listener, submittedAt, result, error));

        return handle;
    }

    /**
     * Runs the full lifecycle of one worker's container to completion,
     * always returning a {@link WorkerResult} rather than throwing — every
     * failure mode reachable from here (bad image, unreachable daemon,
     * container crash mid-run) is caught and translated into
     * {@link WorkerResult#crashed}. Executes entirely on {@link #executor}.
     *
     * <p>A fresh, per-worker host temp directory backing the container's
     * {@code target/} bind mount (see this class's Javadoc) is created here —
     * before {@link #createContainer} is even called, so it is guaranteed to
     * be tracked and cleaned up even if container creation itself fails
     * partway through — and deleted, best-effort, once this worker is fully
     * done, via {@link TempDirectoryCleanup#deleteRecursivelyQuietly}. It must outlive {@link
     * WorkerBatchResultAssembler#buildResult}, which reads that worker's
     * Surefire reports from it, so cleanup only happens after that call
     * (whether it succeeded or the {@code catch} below was taken).
     */
    private WorkerResult runWorker(
            WorkerId workerId, ExecutionBatch batch, Path projectPath, WorkerEventListener listener,
            DockerContainerWorkerHandle handle
    ) {
        // Must happen before any worker of this run gets anywhere near
        // CoverageArtifactStaging#stage — see resetCoverageClassesDirectoryOnce's
        // Javadoc for why a stale canonical classes directory left over from
        // a previous run would otherwise silently corrupt this run's merged
        // coverage report.
        resetCoverageClassesDirectoryOnce(projectPath);
        Instant startedAt = Instant.now();
        String containerId = null;
        Path workerTargetDir = null;
        String logTail;
        DockerWorkerLogCallback logCallback = null;
        WorkerResult result;
        try {
            workerTargetDir = createWorkerTargetDir(workerId);
            activeTempDirs.add(workerTargetDir);
            handle.workerTargetDirCreated(workerTargetDir);
            containerId = createContainer(workerId, batch, projectPath, workerTargetDir);
            activeContainerIds.add(containerId);
            handle.containerCreated(containerId);

            dockerClient.startContainerCmd(containerId).exec();
            WorkerEventListeners.safeEmit(listener, new WorkerEvent.Started(workerId, Instant.now(), batch.id()));

            logCallback = attachLogStream(containerId, workerId, listener);
            int exitCode = dockerClient.waitContainerCmd(containerId)
                    .exec(new WaitContainerResultCallback())
                    .awaitStatusCode(WORKER_EXECUTION_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            drainLogStream(logCallback);
            logTail = logCallback.tailAsText();

            Duration duration = Duration.between(startedAt, Instant.now());
            result = WorkerBatchResultAssembler.buildResult(
                    workerId, batch, projectPath, workerTargetDir, exitCode, duration, logTail,
                    handle.wasTerminationRequested(), listener);
        } catch (Exception e) {
            Duration duration = Duration.between(startedAt, Instant.now());
            // Even on this crash path, workerTargetDir may already hold
            // legitimate partial coverage data (e.g. waitContainerCmd itself
            // throwing, or timing out per WORKER_EXECUTION_TIMEOUT, after the
            // container already exited and wrote jacoco.exec) — stage it
            // through the same path WorkerBatchResultAssembler's own
            // terminationRequested branch uses, rather than always reporting
            // no coverage for this worker.
            List<CoverageReportReference> coverageReports = workerTargetDir != null
                    ? CoverageArtifactStaging.stage(workerId, listener, workerTargetDir, projectPath)
                    : List.of();
            result = WorkerResult.crashed(workerId, batch.id(), List.of(), coverageReports, duration, toFailureDetail(e));
        } finally {
            // Must run on every path, including an exception thrown between
            // attaching the log stream and observing the container's exit
            // (e.g. waitContainerCmd itself throwing) — otherwise the live
            // async log subscription is left open and undrained indefinitely.
            closeQuietly(logCallback);
        }
        cleanupContainer(containerId);
        if (containerId != null) {
            activeContainerIds.remove(containerId);
        }
        TempDirectoryCleanup.deleteRecursivelyQuietly(workerTargetDir);
        if (workerTargetDir != null) {
            activeTempDirs.remove(workerTargetDir);
        }
        WorkerEventListeners.safeEmit(listener, new WorkerEvent.Finished(workerId, Instant.now(), result));
        return result;
    }

    /**
     * Best-effort cleanup invoked from the JVM shutdown hook registered in
     * the constructor: force-removes every container and deletes every
     * per-worker temp directory still tracked in {@link #activeContainerIds}/
     * {@link #activeTempDirs} at JVM exit — i.e. whatever this run's normal
     * {@link #runWorker} cleanup path never got a chance to reach because the
     * JVM was interrupted first by a genuine, JVM-observable termination
     * request (Ctrl-C at an interactive console, or {@code SIGTERM} on
     * Linux/macOS). Cannot help against a hard kill (Linux/macOS {@code
     * SIGKILL}/the OOM-killer, or Windows {@code TerminateProcess} — which,
     * per this class's Javadoc, is in practice the *only* way an external
     * caller can tear down a plain console JVM process on Windows), since
     * none of those give the JVM any chance to run this or any other code;
     * this only covers terminations the JVM gets a chance to react to.
     */
    private void forceCleanupTrackedResources() {
        for (String containerId : activeContainerIds) {
            try {
                dockerClient.removeContainerCmd(containerId).withForce(true).withRemoveVolumes(true).exec();
            } catch (RuntimeException e) {
                // Best-effort JVM-shutdown cleanup only.
            }
        }
        for (Path tempDir : activeTempDirs) {
            TempDirectoryCleanup.deleteRecursivelyQuietly(tempDir);
        }
    }

    /**
     * Resets the canonical coverage classes directory (see {@link
     * CoverageArtifactStaging#resetCanonicalClassesDirectory}) exactly once
     * per {@link DockerWorkerAdapter} instance — i.e. exactly once per run,
     * since a composition root builds a fresh adapter per CLI invocation
     * (see {@code Main#buildUseCase}) — regardless of how many workers race
     * to call this.
     *
     * <p><b>Why this can't just be "create if absent."</b> {@code
     * JacocoCoverageMergeAdapter} deliberately leaves the canonical classes
     * directory on disk after a successful merge (only the raw staged {@code
     * .exec} files are cleaned up). Without this reset, a second
     * build-runner run against the same, possibly-since-edited project would
     * see {@link CoverageArtifactStaging#stage}'s "first worker to finish
     * wins" check already satisfied by the *previous* run's leftover
     * classes, silently skip staging entirely, and end up correlating this
     * run's freshly merged {@code .exec} data against stale bytecode from
     * the earlier run — a wrong report with no error to signal it.
     *
     * <p><b>Why a plain {@code compareAndSet} guard is not enough on its
     * own.</b> If two workers finish at nearly the same moment and only the
     * {@link #coverageClassesDirReset} flag itself were checked-and-set
     * without also blocking on {@link #coverageClassesDirResetLock}, a
     * "loser" of the {@code compareAndSet} could reach {@link
     * CoverageArtifactStaging#stage} and stage its own classes *before* the
     * "winner" had actually finished deleting the directory — the winner's
     * (now-redundant, but still in-flight) delete would then wipe out what
     * the loser just staged. This method's actual delete and the {@code
     * true} flag it publishes only ever happen together, inside the same
     * {@code synchronized} block, and every other worker's own call blocks
     * on that same lock until it is released — so any worker that returns
     * from this method, having either performed the reset itself or waited
     * for another worker's reset to finish, is guaranteed the reset has
     * already happened by the time it can possibly reach {@link
     * CoverageArtifactStaging#stage} later in {@link #runWorker}.
     */
    private void resetCoverageClassesDirectoryOnce(Path projectPath) {
        if (coverageClassesDirReset.get()) {
            return;
        }
        synchronized (coverageClassesDirResetLock) {
            if (coverageClassesDirReset.get()) {
                return;
            }
            CoverageArtifactStaging.resetCanonicalClassesDirectory(projectPath);
            coverageClassesDirReset.set(true);
        }
    }

    /**
     * Creates the fresh, per-worker host directory that backs this worker's
     * isolated {@code target/} bind mount — see this class's Javadoc and
     * {@link #createContainer}. Mirrors {@link DockerWorkerImageProvisioner
     * #extractBuildContext}'s use of {@link Files#createTempDirectory} for
     * the same reason: a real filesystem directory is required to bind-mount
     * into the container, and the OS temp directory is a safe, always-writable
     * place to put it.
     *
     * @throws UncheckedIOException if the temp directory could not be
     *                               created (e.g. the host's temp filesystem
     *                               is full or unwritable); caught by {@link
     *                               #runWorker}'s catch-all like every other
     *                               container-creation failure and reported
     *                               as a worker crash
     */
    private static Path createWorkerTargetDir(WorkerId workerId) {
        try {
            return Files.createTempDirectory("build-runner-worker-target-");
        } catch (IOException e) {
            throw new UncheckedIOException(
                    "failed to create a per-worker isolated target directory for worker " + workerId.value(), e);
        }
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
            DockerContainerWorkerHandle handle, WorkerId workerId, ExecutionBatch batch, Path projectPath,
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
        // handle.workerTargetDir() reflects whatever runWorker had already
        // recorded (via workerTargetDirCreated) before whatever escaped it
        // here — e.g. an Error rather than an Exception, which runWorker's
        // own catch does not intercept. If the directory was created, it may
        // already hold legitimate partial coverage data, same as the crash
        // path inside runWorker's own catch block; only fall back to no
        // coverage when it was never created at all.
        Path workerTargetDir = handle.workerTargetDir();
        List<CoverageReportReference> coverageReports = workerTargetDir != null
                ? CoverageArtifactStaging.stage(workerId, listener, workerTargetDir, projectPath)
                : List.of();
        WorkerResult crashed = WorkerResult.crashed(workerId, batch.id(), List.of(), coverageReports, duration, toFailureDetail(cause));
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
     * bind-mounting {@code projectPath} (read-only), {@code workerTargetDir}
     * (read-write, at {@code <CONTAINER_PROJECT_DIR>/target}) and the local
     * Maven repository cache so the worker image's entrypoint has the
     * project's source, an isolated place to write its own build state, and
     * a warm dependency cache to run against — see this class's Javadoc on
     * "Project source access". Also caps the container's CPU and memory to
     * exactly {@link #describePerWorkerCost()}'s values, so a runaway worker
     * cannot consume unbounded host resources and the pre-flight capacity
     * estimate stays true rather than merely advisory.
     *
     * @param workerTargetDir this worker's own host temp directory (see
     *                        {@link #createWorkerTargetDir}), never shared
     *                        with any other worker, so concurrent {@code mvn
     *                        test} runs can never race on the same {@code
     *                        target/} directory
     */
    private String createContainer(WorkerId workerId, ExecutionBatch batch, Path projectPath, Path workerTargetDir) {
        ensureHostProjectTargetDirExists(projectPath);
        ResourceProfile perWorkerCost = describePerWorkerCost();
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withBinds(
                        new Bind(
                                projectPath.toAbsolutePath().normalize().toString(),
                                new Volume(CONTAINER_PROJECT_DIR),
                                AccessMode.ro),
                        new Bind(
                                workerTargetDir.toAbsolutePath().normalize().toString(),
                                new Volume(CONTAINER_PROJECT_DIR + "/target")),
                        new Bind(
                                DEFAULT_MAVEN_REPOSITORY_DIR.toString(),
                                new Volume(CONTAINER_M2_DIR),
                                AccessMode.ro))
                .withNanoCPUs(perWorkerCost.cpuCores() * NANO_CPUS_PER_CORE)
                .withMemory(perWorkerCost.memoryBytes())
                .withPidsLimit(MAX_PIDS_PER_WORKER)
                .withNetworkMode(NETWORK_MODE_NONE);
        CreateContainerResponse response = dockerClient.createContainerCmd(workerImage)
                .withName(CONTAINER_NAME_PREFIX + workerId.value())
                .withCmd(buildCommand(batch))
                .withWorkingDir(CONTAINER_PROJECT_DIR)
                .withHostConfig(hostConfig)
                .exec();
        return response.getId();
    }

    /**
     * Ensures the host project's own {@code target/} subdirectory exists
     * before this worker's container is created. {@link #createContainer}
     * binds {@code projectPath} read-only at {@value #CONTAINER_PROJECT_DIR}
     * and then layers {@code workerTargetDir} read-write on top of {@code
     * <CONTAINER_PROJECT_DIR>/target} — but Docker/runc can only create that
     * nested mountpoint if it already exists inside the read-only parent. On
     * a fresh checkout or right after {@code mvn clean} (no host {@code
     * target/} directory at all), container creation would otherwise fail
     * for every worker with an OCI runtime "read-only file system" error,
     * defeating this tool's entire purpose. The pre-created directory's
     * contents (if any) are irrelevant: the per-worker read-write bind fully
     * occludes it inside the container.
     *
     * @throws UncheckedIOException if the directory could not be created
     *                               (e.g. the host project directory is
     *                               itself unwritable); caught by {@link
     *                               #runWorker}'s catch-all like every other
     *                               container-creation failure and reported
     *                               as a worker crash
     */
    private static void ensureHostProjectTargetDirExists(Path projectPath) {
        Path hostTargetDir = projectPath.toAbsolutePath().normalize().resolve("target");
        try {
            Files.createDirectories(hostTargetDir);
        } catch (IOException e) {
            throw new UncheckedIOException(
                    "failed to ensure the host project's target/ directory exists at " + hostTargetDir
                            + " (required as a bind-mount point before container creation)", e);
        }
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
