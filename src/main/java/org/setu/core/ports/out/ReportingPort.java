package org.setu.core.ports.out;

import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.event.WorkerEvent;

/**
 * The sole channel through which the core reports execution progress and
 * outcome to the outside world.
 *
 * <p>Per CLAUDE.md, "only the renderer owns console output": no other core
 * service may format or print anything. Every core service that needs to
 * surface progress or results depends only on this interface, never on a
 * concrete rendering technology (console, file, future web dashboard, etc).
 * Implementations are responsible for all formatting and presentation
 * decisions — the core hands over plain domain events and summaries only.
 *
 * <p>Implementations must be safe for concurrent invocation. Multiple workers
 * run in parallel, each with its own single logical stream of events (per
 * {@code WorkerPort}'s contract), but {@link #onWorkerEvent} itself may be
 * called from multiple worker threads at the same time — there is no
 * cross-worker ordering or mutual-exclusion guarantee between them.
 */
public interface ReportingPort {

    /**
     * Called for every structured event a worker emits while executing its
     * batch, as it happens, so implementations can stream output live (per
     * CLAUDE.md's logging philosophy) rather than only after the fact.
     *
     * <p>May be invoked concurrently by multiple in-flight workers; see the
     * class-level contract above.
     *
     * @param event the worker event to report
     */
    void onWorkerEvent(WorkerEvent event);

    /**
     * Called exactly once, after every worker has finished (successfully,
     * with failed tests, or crashed), with the final aggregated outcome.
     *
     * @param summary the final execution summary
     */
    void onExecutionSummary(ExecutionSummary summary);
}
