package org.setu.core.ports.in;

import org.setu.core.domain.ExecutionRequest;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.exception.InsufficientCapacityException;
import org.setu.core.domain.exception.ProjectAnalysisException;
import org.setu.core.domain.exception.TestDiscoveryException;

/**
 * The single entry point the CLI (or any future input adapter) calls to run
 * a full build-runner execution.
 *
 * <p>Per CLAUDE.md's layer mapping, the CLI's job stops at parsing
 * arguments, validating configuration, invoking this use case, and turning
 * its outcome into an exit code — it must contain no scheduling logic
 * itself. Everything from project analysis through worker orchestration and
 * result aggregation happens behind this interface.
 *
 * <p>Live progress (worker events, log lines, the final summary) is not
 * returned here; it is pushed to a {@code ReportingPort} by the
 * implementation as execution proceeds. This method's return value is only
 * the terminal outcome, for the caller to turn into an exit code.
 */
public interface RunExecutionUseCase {

    /**
     * Runs a complete execution for the given request: analyzes the project,
     * discovers tests, schedules and runs workers, and aggregates the
     * result.
     *
     * <p>Worker-level failures (a failed test, or a worker crashing
     * mid-batch) are never thrown from this method — they are collected and
     * reflected in the returned {@link ExecutionSummary}, per CLAUDE.md's
     * error-handling rule that a worker failure must not by itself terminate
     * the whole execution. Only pre-flight failures, which occur before any
     * worker has started and leave nothing meaningful to aggregate, are
     * thrown.
     *
     * <p>Pre-flight failures deliberately bypass {@code ReportingPort}: there
     * is no execution to report progress on yet, so this method throws them
     * directly to the caller rather than routing them through the same
     * channel as worker events and summaries. The input adapter that calls
     * this use case (the CLI, per CLAUDE.md's layer mapping) is responsible
     * for presenting these exceptions to the user — this is the one
     * exception CLAUDE.md's "only the renderer owns console output" rule
     * must carve out, since by definition no renderer has been engaged yet.
     *
     * @param request the validated execution configuration
     * @return the final, aggregated outcome of the execution
     * @throws InsufficientCapacityException if {@code request.maxParallelWorkers()}
     *                                        exceeds what the execution
     *                                        technology can currently
     *                                        support; the cheapest pre-flight
     *                                        check, so it is thrown before
     *                                        project analysis even begins
     * @throws ProjectAnalysisException if the project could not be analyzed
     * @throws TestDiscoveryException   if tests could not be discovered
     */
    ExecutionSummary run(ExecutionRequest request);
}
