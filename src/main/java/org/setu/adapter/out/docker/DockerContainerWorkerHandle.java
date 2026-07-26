package org.setu.adapter.out.docker;

import com.github.dockerjava.api.DockerClient;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.ports.out.WorkerPort;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link WorkerPort.WorkerHandle} backing a single Docker container started by
 * {@link DockerWorkerAdapter}.
 *
 * <p>This handle is returned by {@link DockerWorkerAdapter#submit} before the
 * backing container necessarily exists yet (container creation happens
 * asynchronously). To honor {@link WorkerPort.WorkerHandle#terminate()}'s
 * contract of being callable at any point in a worker's lifecycle — including
 * the instant right after {@code submit} returns, before the adapter's
 * background task has even created the container — this class tracks the
 * container id as it becomes available via {@link #containerCreated} and
 * replays a pending termination request against it once it does:
 * <ul>
 *     <li>if {@link #terminate()} is called before the container id is known,
 *     it only records the request; {@link #containerCreated} checks for that
 *     recorded request and issues the stop itself once the id is set;</li>
 *     <li>if {@link #terminate()} is called after the container id is known,
 *     it issues the stop directly.</li>
 * </ul>
 * Either way, at most one {@code stopContainerCmd} is ever issued (guarded by
 * {@link #stopIssued}), and the Docker call itself is best-effort: any
 * failure (already stopped, already removed, never started) is swallowed here
 * because {@link DockerWorkerAdapter}'s run loop is what actually observes the
 * container's true end state and completes {@link #result()} accordingly —
 * this method only ever requests an early stop, it never completes the
 * result itself.
 */
final class DockerContainerWorkerHandle implements WorkerPort.WorkerHandle {

    /** Grace period given to the container to stop on its own before Docker forcibly kills it. */
    private static final int STOP_TIMEOUT_SECONDS = 10;

    private final DockerClient dockerClient;
    private final WorkerId workerId;
    private final BatchId batchId;
    private final CompletableFuture<WorkerResult> resultFuture = new CompletableFuture<>();
    private final AtomicBoolean terminateRequested = new AtomicBoolean(false);
    private final AtomicBoolean stopIssued = new AtomicBoolean(false);
    private volatile String containerId;
    private volatile Path workerTargetDir;

    DockerContainerWorkerHandle(DockerClient dockerClient, WorkerId workerId, BatchId batchId) {
        this.dockerClient = Objects.requireNonNull(dockerClient, "dockerClient must not be null");
        this.workerId = Objects.requireNonNull(workerId, "workerId must not be null");
        this.batchId = Objects.requireNonNull(batchId, "batchId must not be null");
    }

    @Override
    public WorkerId workerId() {
        return workerId;
    }

    @Override
    public BatchId batchId() {
        return batchId;
    }

    @Override
    public CompletableFuture<WorkerResult> result() {
        return resultFuture;
    }

    /**
     * @return {@code true} if {@link #terminate()} was ever called on this
     * handle, regardless of whether the underlying container had started yet
     * or has since finished on its own. Consulted by {@link DockerWorkerAdapter}
     * when building the final {@link WorkerResult}, so that an early stop is
     * reported as a worker crash (per {@link org.setu.core.domain.event.WorkerEvent.Failure}'s
     * documented "crashes or is killed" case) rather than as an ordinary
     * non-zero exit code being misread as every test having failed.
     */
    boolean wasTerminationRequested() {
        return terminateRequested.get();
    }

    /**
     * Records the id of the container backing this worker, once
     * {@link DockerWorkerAdapter}'s background task has created it. If a
     * termination request already arrived before this point, it is honored
     * immediately.
     */
    void containerCreated(String containerId) {
        this.containerId = Objects.requireNonNull(containerId, "containerId must not be null");
        if (terminateRequested.get()) {
            issueStopIfNeeded();
        }
    }

    /**
     * Records this worker's per-worker host temp directory (see {@code
     * DockerWorkerAdapter#createWorkerTargetDir}) as soon as {@link
     * DockerWorkerAdapter#runWorker} creates it — before container creation
     * is even attempted, mirroring {@link #containerCreated}'s "track before
     * it can fail" pattern. Read back by {@link DockerWorkerAdapter
     * #completeHandle} so that even a worker outcome reached via an
     * exceptional path {@code runWorker} itself never caught (e.g. an {@link
     * Error} rather than an {@link Exception}) can still stage whatever
     * partial coverage data this directory holds, instead of always
     * reporting none for that crash path.
     */
    void workerTargetDirCreated(Path workerTargetDir) {
        this.workerTargetDir = Objects.requireNonNull(workerTargetDir, "workerTargetDir must not be null");
    }

    /**
     * @return this worker's per-worker host temp directory, or {@code null}
     * if {@link #workerTargetDirCreated} was never called (e.g. the worker
     * failed before even creating one)
     */
    Path workerTargetDir() {
        return workerTargetDir;
    }

    @Override
    public void terminate() {
        if (resultFuture.isDone()) {
            // Safe no-op per WorkerHandle's contract: the worker already
            // finished (normally, crashed, or via an earlier terminate()
            // call), so there is nothing left to stop.
            return;
        }
        terminateRequested.set(true);
        if (containerId != null) {
            issueStopIfNeeded();
        }
        // If containerId is still null, containerCreated(...) will issue the
        // stop itself as soon as the container exists.
    }

    private void issueStopIfNeeded() {
        if (stopIssued.compareAndSet(false, true)) {
            try {
                dockerClient.stopContainerCmd(containerId).withTimeout(STOP_TIMEOUT_SECONDS).exec();
            } catch (RuntimeException e) {
                // Best-effort: the container may not have been running yet,
                // may already have stopped/exited on its own, or the daemon
                // may be briefly unreachable. Whatever the outcome, the run
                // loop's own wait-for-exit path is what ultimately observes
                // the container's end state and completes result().
            }
        }
    }
}
