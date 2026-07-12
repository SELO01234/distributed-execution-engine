package org.setu.core.service;

import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.ResourceProfile;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.ports.out.WorkerPort;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Owns the lifecycle of workers: starting one per batch, monitoring them to
 * completion, and handling failures — including, when configured, stopping
 * the rest of the run as soon as one worker fails.
 *
 * <p>Must contain no scheduling logic: batches arrive already formed, and
 * this class never decides how tests are grouped, only how the workers
 * running them are started, watched, and stopped. Depends only on
 * {@link WorkerPort}; how a worker is actually executed (Docker container or
 * otherwise) is entirely opaque to this class.
 */
public final class WorkerManager {

    private final WorkerPort workerPort;
    private final Executor terminationExecutor;

    /**
     * Creates a manager using an internally managed executor to run
     * {@link WorkerPort.WorkerHandle#terminate()} calls triggered by
     * {@link #watchForFirstFailure}.
     *
     * @param workerPort starts and monitors workers; see {@link WorkerPort}
     */
    public WorkerManager(WorkerPort workerPort) {
        this(workerPort, Executors.newCachedThreadPool(daemonThreadFactory()));
    }

    /**
     * Creates a manager with every infrastructure dependency injected.
     *
     * @param workerPort           starts and monitors workers; see {@link WorkerPort}
     * @param terminationExecutor  runs the {@link WorkerPort.WorkerHandle#terminate()}
     *                             calls triggered by a first-failure detection
     *                             in {@link #watchForFirstFailure}, so that a
     *                             blocking {@code terminate()} implementation
     *                             (see that method's Javadoc) never runs on the
     *                             shared {@link java.util.concurrent.ForkJoinPool#commonPool()}
     */
    public WorkerManager(WorkerPort workerPort, Executor terminationExecutor) {
        this.workerPort = Objects.requireNonNull(workerPort, "workerPort must not be null");
        this.terminationExecutor = Objects.requireNonNull(terminationExecutor, "terminationExecutor must not be null");
    }

    /**
     * Starts one worker per batch and waits for all of them to finish,
     * collecting every result rather than aborting on the first failure —
     * unless {@code failFast} is set.
     *
     * <p>Per CLAUDE.md's error-handling rule, a worker failure (a crash, or
     * a failed test reported via a {@link org.setu.core.domain.event.WorkerEvent.TestCompleted})
     * does not by itself stop this method from waiting for and collecting
     * every other worker's result. When {@code failFast} is {@code true},
     * the first such failure instead terminates every other still-running
     * worker; each terminated worker's own result is still collected (worker
     * implementations are contractually required to complete their result
     * even when terminated), so the returned list always has exactly one
     * entry per batch.
     *
     * <p>A batch can also fail to even start if {@link WorkerPort#submit}
     * itself throws (e.g. the execution technology is unreachable). That is
     * treated exactly like any other worker failure rather than propagating
     * out of this method: it never terminates already-started workers unless
     * {@code failFast} is set, in which case they are terminated immediately
     * so nothing keeps running unmonitored, and any batch not yet submitted
     * when that happens is recorded as failed rather than started at all.
     * This guarantees no worker is ever started and then left with no handle
     * to await or terminate it. When a submission failure has already
     * triggered this immediate termination, {@link #watchForFirstFailure} is
     * not additionally registered on those same handles — every one of them
     * is already being (or has already been) terminated, so watching for a
     * first failure among them would only rediscover that and terminate them
     * all over again.
     *
     * @param batches     the batches to run, one worker per batch
     * @param projectPath the root directory of the project under test,
     *                    forwarded unchanged to every {@link WorkerPort#submit}
     *                    call so each worker can access the project's source
     *                    (see that method's Javadoc)
     * @param failFast    whether the first worker failure should stop the rest
     *                    of the run early
     * @param listener    forwards every worker event live (e.g. to a
     *                    reporting port) as it is emitted by any worker
     * @return one result per batch, in the same order as {@code batches}
     */
    public List<WorkerResult> runBatches(
            List<ExecutionBatch> batches,
            Path projectPath,
            boolean failFast,
            WorkerPort.WorkerEventListener listener
    ) {
        Objects.requireNonNull(batches, "batches must not be null");
        Objects.requireNonNull(projectPath, "projectPath must not be null");
        Objects.requireNonNull(listener, "listener must not be null");

        WorkerResult[] results = new WorkerResult[batches.size()];
        List<WorkerPort.WorkerHandle> startedHandles = new ArrayList<>();
        Map<WorkerPort.WorkerHandle, Integer> resultIndexByHandle = new HashMap<>();
        boolean abortRemainingSubmissions = false;

        for (int i = 0; i < batches.size(); i++) {
            ExecutionBatch batch = batches.get(i);
            if (abortRemainingSubmissions) {
                results[i] = unstartedResult(batch,
                        "batch was never submitted: execution was aborted after an earlier failure");
                continue;
            }
            try {
                WorkerPort.WorkerHandle handle = workerPort.submit(batch, projectPath, listener);
                startedHandles.add(handle);
                resultIndexByHandle.put(handle, i);
            } catch (RuntimeException submissionFailure) {
                results[i] = unstartedResult(batch, describeSubmissionFailure(submissionFailure));
                if (failFast) {
                    abortRemainingSubmissions = true;
                    startedHandles.forEach(WorkerPort.WorkerHandle::terminate);
                }
            }
        }

        if (failFast && !startedHandles.isEmpty() && !abortRemainingSubmissions) {
            watchForFirstFailure(startedHandles);
        }

        resultIndexByHandle.forEach((handle, index) -> results[index] = awaitResult(handle));

        return List.of(results);
    }

    /**
     * Relays the underlying {@link WorkerPort}'s report of the total resource
     * capacity currently available to run workers, so that callers needing a
     * pre-flight capacity picture (e.g. {@code ExecutionOrchestrator}) only
     * need a reference to this manager rather than a separate {@link WorkerPort}
     * reference alongside it.
     *
     * @return the total resource capacity currently available
     */
    public ResourceProfile describeAvailableCapacity() {
        return workerPort.describeAvailableCapacity();
    }

    /**
     * Relays the underlying {@link WorkerPort}'s report of a single worker's
     * expected resource footprint, so that callers needing a pre-flight
     * capacity picture (e.g. {@code ExecutionOrchestrator}) only need a
     * reference to this manager rather than a separate {@link WorkerPort}
     * reference alongside it.
     *
     * @return the estimated resource footprint of a single worker
     */
    public ResourceProfile describePerWorkerCost() {
        return workerPort.describePerWorkerCost();
    }

    /**
     * Registers a completion callback on every handle that terminates all
     * other handles as soon as any one of them finishes with a failure
     * (crash, failed test, or an unexpected exceptional completion),
     * regardless of the order in which workers actually finish.
     *
     * <p>The callback runs asynchronously (never on the thread that actually
     * completed the future) so that a slow or blocking {@link WorkerPort.WorkerHandle#terminate()}
     * implementation — plausible for a real execution technology, e.g. an
     * HTTP round-trip to stop a Docker container — can never stall whatever
     * thread an adapter uses to signal a worker's completion. It runs on this
     * manager's own {@link #terminationExecutor} rather than the implicit
     * {@link java.util.concurrent.ForkJoinPool#commonPool()} that a bare
     * {@code whenCompleteAsync} call would use, since {@code terminate()} is
     * documented as possibly blocking and must never be allowed to starve
     * that shared, process-wide pool.
     */
    private void watchForFirstFailure(List<WorkerPort.WorkerHandle> handles) {
        AtomicBoolean alreadyAborted = new AtomicBoolean(false);
        for (WorkerPort.WorkerHandle handle : handles) {
            handle.result().whenCompleteAsync((result, error) -> {
                boolean failed = error != null || result.isCrashed() || result.failedCount() > 0;
                if (failed && alreadyAborted.compareAndSet(false, true)) {
                    handles.stream()
                            .filter(other -> other != handle)
                            .forEach(WorkerPort.WorkerHandle::terminate);
                }
            }, terminationExecutor);
        }
    }

    /**
     * Builds a synthetic crashed result for a batch that never started
     * running at all, so that {@link #runBatches} can always return exactly
     * one result per input batch even when a worker was never even
     * submitted.
     */
    private static WorkerResult unstartedResult(ExecutionBatch batch, String message) {
        WorkerId syntheticWorkerId = new WorkerId("unsubmitted-" + batch.id().value());
        FailureDetail failure = new FailureDetail(null, message, null);
        return WorkerResult.crashed(syntheticWorkerId, batch.id(), List.of(), Duration.ZERO, failure);
    }

    private static String describeSubmissionFailure(RuntimeException submissionFailure) {
        String detail = submissionFailure.getMessage() != null
                ? submissionFailure.getMessage()
                : submissionFailure.getClass().getName();
        return "failed to submit batch to a worker: " + detail;
    }

    /**
     * Awaits a single handle's result, translating an unexpected exceptional
     * completion into a crashed {@link WorkerResult} so that every caller of
     * {@link #runBatches} can rely on getting exactly one result per batch,
     * never a thrown exception. This is a defensive fallback: well-behaved
     * {@link WorkerPort.WorkerHandle} implementations are expected to always
     * complete their result with a value (see the handle's contract), so
     * this path should be rare in practice.
     */
    private WorkerResult awaitResult(WorkerPort.WorkerHandle handle) {
        try {
            return handle.result().join();
        } catch (CompletionException | CancellationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            String message = cause.getMessage() != null
                    ? cause.getMessage()
                    : "Worker terminated abnormally without reporting a result";
            FailureDetail failure = new FailureDetail(cause.getClass().getName(), message, stackTraceOf(cause));
            return WorkerResult.crashed(handle.workerId(), handle.batchId(), List.of(), Duration.ZERO, failure);
        }
    }

    private static String stackTraceOf(Throwable throwable) {
        StringWriter buffer = new StringWriter();
        throwable.printStackTrace(new PrintWriter(buffer));
        return buffer.toString();
    }

    /**
     * Names and daemonizes threads backing the default {@link #terminationExecutor}
     * so a hung or slow {@link WorkerPort.WorkerHandle#terminate()} call never
     * keeps the JVM alive on its own.
     */
    private static ThreadFactory daemonThreadFactory() {
        AtomicLong threadSequence = new AtomicLong();
        return runnable -> {
            Thread thread = new Thread(runnable, "worker-manager-termination-" + threadSequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
