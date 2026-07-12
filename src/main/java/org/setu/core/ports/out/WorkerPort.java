package org.setu.core.ports.out;

import org.setu.core.domain.BatchId;
import org.setu.core.domain.ExecutionBatch;
import org.setu.core.domain.ResourceProfile;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.event.WorkerEvent;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/**
 * Runs a single {@link ExecutionBatch} on an isolated worker, exposing a
 * structured protocol rather than a synchronous "run and return" call.
 *
 * <p>Per CLAUDE.md, a worker "exposes a protocol rather than simply running
 * shell commands", emits a stream of structured {@link WorkerEvent}s as it
 * runs, and "must never communicate directly with the console". A
 * synchronous method that only returned a final {@link WorkerResult} would
 * lose that: there would be nowhere for live progress and log lines to flow
 * to before the batch finished, breaking the logging philosophy's
 * requirement that every log line be streamed in real time. This port is
 * therefore event-driven: {@link #submit} takes a listener that is invoked
 * for every event as it occurs, and returns a {@link WorkerHandle} the
 * caller can use to await the eventual result or terminate the worker early.
 *
 * <p>Implementations own the full lifecycle of the underlying execution
 * technology (e.g. a Docker container): starting it, streaming its output as
 * events, and cleaning it up once the batch finishes or the handle is
 * terminated. Callers (the {@code WorkerManager} service) only ever see this
 * abstraction, never the concrete technology.
 */
public interface WorkerPort {

    /**
     * Starts a new worker running the given batch.
     *
     * <p>This call must not block waiting for the batch to finish; it starts
     * the worker and returns immediately with a handle representing the
     * in-flight execution.
     *
     * @param batch       the batch of test units to execute
     * @param projectPath the root directory of the project under test, as
     *                    validated and resolved by the calling input adapter.
     *                    Test discovery only identifies <em>which</em> tests
     *                    to run; a worker still needs the project's actual
     *                    source to run them against, so this is handed to
     *                    every worker alongside its batch. An implementation
     *                    that runs workers on the same host (e.g. inside a
     *                    Docker container) is expected to make this
     *                    directory available to the worker (e.g. via a bind
     *                    mount); how it does so is an adapter concern.
     * @param listener    invoked for every {@link WorkerEvent} the worker
     *                    emits, for as long as the worker runs; implementations
     *                    must call it from a single logical stream of events
     *                    per worker (events for one worker are not delivered
     *                    concurrently with each other) and must never let a
     *                    listener exception abort the worker
     * @return a handle to the started worker
     * @throws RuntimeException if the worker cannot even be started (e.g. the
     *                           execution technology is unreachable). This is
     *                           the sanctioned way to report a failure to
     *                           <em>start</em> a worker, as distinct from a
     *                           failure discovered after it started, which is
     *                           instead reported through the returned
     *                           handle's {@link WorkerHandle#result()} (using
     *                           {@link WorkerResult#crashed}). Callers must be
     *                           prepared to catch this and treat the batch as
     *                           failed rather than started — no handle exists
     *                           to await or terminate in this case.
     */
    WorkerHandle submit(ExecutionBatch batch, Path projectPath, WorkerEventListener listener);

    /**
     * Reports the total resource capacity this execution technology
     * currently has available to run worker containers.
     *
     * <p>Implementations report whatever the underlying execution technology
     * itself considers available. For example, a Docker-backed
     * implementation would report whatever the Docker daemon reports for
     * itself, which correctly reflects platform-specific realities — such as
     * a Docker Desktop VM's configured resource allocation on Windows/macOS —
     * rather than the raw host machine's specs. Used together with
     * {@link #describePerWorkerCost()} by a pre-flight capacity check to
     * compute how many workers the host can actually support before any are
     * started.
     *
     * <p>This call must not block excessively: implementations are expected
     * to make at most one lightweight daemon/API call to answer it, not to
     * perform any expensive discovery, polling, or benchmarking.
     *
     * @return the total resource capacity currently available
     */
    ResourceProfile describeAvailableCapacity();

    /**
     * Reports the resource footprint a single worker is expected to consume,
     * as declared by the concrete execution technology.
     *
     * <p>For example, a Docker-backed implementation would read this from
     * labels on the worker image, falling back to a documented default if the
     * image declares none. Used together with {@link #describeAvailableCapacity()}
     * by a pre-flight capacity check to compute how many workers the host can
     * actually support before any are started.
     *
     * @return the estimated resource footprint of a single worker
     */
    ResourceProfile describePerWorkerCost();

    /**
     * Receives {@link WorkerEvent}s pushed live by a worker as it executes
     * its batch.
     *
     * <p>A separate, named interface (rather than a bare {@code Consumer})
     * so the delivery contract above can be documented once and referenced
     * from every call site (a {@code WorkerManager} forwarding events, an
     * orchestrator relaying them to a {@code ReportingPort}, etc).
     */
    @FunctionalInterface
    interface WorkerEventListener {
        void onWorkerEvent(WorkerEvent event);
    }

    /**
     * A handle to a single worker's in-flight or completed execution.
     *
     * <p>Implementations must complete {@link #result()} exactly once,
     * whether the worker finishes normally, crashes, or is stopped early via
     * {@link #terminate()} — in every case with a {@link WorkerResult}
     * (using {@link WorkerResult#crashed} for abnormal endings), not by
     * failing the future. This keeps every consumer of worker results (the
     * result aggregator in particular) able to treat all outcomes uniformly.
     * A future may still complete exceptionally in the rare case of an
     * infrastructure fault so severe the adapter cannot construct even a
     * crashed {@code WorkerResult}; callers must be prepared for that as a
     * fallback, not the expected path.
     */
    interface WorkerHandle {

        /**
         * @return the identifier of the worker backing this handle
         */
        WorkerId workerId();

        /**
         * @return the identifier of the batch this worker was assigned
         */
        BatchId batchId();

        /**
         * @return a future that completes with this worker's result once it
         * finishes running its batch, crashes, or is terminated
         */
        CompletableFuture<WorkerResult> result();

        /**
         * Requests that this worker stop as soon as possible, without
         * necessarily finishing its assigned batch (e.g. because another
         * worker already failed and the execution is configured to fail
         * fast). Implementations must still complete {@link #result()}
         * afterwards, reflecting whatever the worker managed to report
         * before stopping.
         *
         * <p>Implementations must treat this as a safe no-op if {@link #result()}
         * has already completed, whether normally, via crash, or via an
         * earlier call to this method. Callers (the {@code WorkerManager}
         * service) may call {@code terminate()} on any handle regardless of
         * whether it is still in flight, and may call it more than once.
         *
         * <p>Unlike {@link #submit}, this call is <strong>not</strong>
         * required to be non-blocking: an implementation backed by a real
         * execution technology may take noticeable time to stop it (e.g. an
         * HTTP round-trip to stop a Docker container), so callers must never
         * invoke this synchronously on a thread that must stay responsive
         * (e.g. inline within another handle's completion callback).
         */
        void terminate();
    }
}
