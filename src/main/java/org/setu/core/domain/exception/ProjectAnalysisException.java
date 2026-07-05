package org.setu.core.domain.exception;

/**
 * Signals that a {@link org.setu.core.ports.out.ProjectAnalysisPort} could
 * not detect the project's build tool, validate its structure, or otherwise
 * collect the metadata required before test discovery can proceed.
 *
 * <p>This is a pre-flight failure: it occurs before any worker has been
 * started, so unlike worker-level failures (which are collected into an
 * {@link org.setu.core.domain.ExecutionSummary} rather than thrown), there is
 * nothing meaningful to aggregate yet. It propagates out of
 * {@link org.setu.core.ports.in.RunExecutionUseCase#run} for the calling
 * adapter to translate into a failure exit code.
 */
public class ProjectAnalysisException extends RuntimeException {

    public ProjectAnalysisException(String message) {
        super(message);
    }

    public ProjectAnalysisException(String message, Throwable cause) {
        super(message, cause);
    }
}
