package org.setu.core.domain.exception;

/**
 * Signals that the execution technology's currently available capacity
 * cannot support the requested {@code --max-workers} value.
 *
 * <p>Thrown by a pre-flight capacity check that compares
 * {@link org.setu.core.ports.out.WorkerPort#describeAvailableCapacity()}
 * against {@link org.setu.core.ports.out.WorkerPort#describePerWorkerCost()}
 * before any worker is started. This is a pre-flight failure: it occurs
 * before any worker has been started, so unlike worker-level failures (which
 * are collected into an {@link org.setu.core.domain.ExecutionSummary} rather
 * than thrown), there is nothing meaningful to aggregate yet. It propagates
 * out of {@link org.setu.core.ports.in.RunExecutionUseCase#run} for the
 * calling adapter to translate into a failure exit code.
 */
public class InsufficientCapacityException extends RuntimeException {

    public InsufficientCapacityException(String message) {
        super(message);
    }

    public InsufficientCapacityException(String message, Throwable cause) {
        super(message, cause);
    }
}
