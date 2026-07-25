package org.setu.core.domain.exception;

/**
 * Signals that a {@link org.setu.core.ports.out.CoverageMergePort} could not
 * merge the raw per-worker coverage data it was given into a single report
 * (e.g. a staged {@code .exec} file was corrupt or unreadable, or the merged
 * report could not be written).
 *
 * <p>This is distinct from "there was nothing to merge" — a project that
 * produced no coverage data at all (every worker crashed before running a
 * test, or the project has coverage disabled) is not an error and must be
 * represented by an empty {@code Optional} result from the port, not this
 * exception. This exception is reserved for a merge that was attempted, with
 * genuine input, and failed. It occurs after every worker has already
 * finished, so — unlike worker-level failures, which are collected into an
 * {@link org.setu.core.domain.ExecutionSummary} rather than thrown — there is
 * no remaining execution to protect by swallowing it; it propagates out of
 * {@link org.setu.core.service.ResultAggregator#aggregate} for the calling
 * adapter to translate into a failure exit code.
 */
public class CoverageMergeException extends RuntimeException {

    public CoverageMergeException(String message) {
        super(message);
    }

    public CoverageMergeException(String message, Throwable cause) {
        super(message, cause);
    }
}
