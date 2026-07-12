package org.setu.adapter.out.docker;

import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.ports.out.WorkerPort;

/**
 * Shared helper for dispatching a {@link WorkerEvent} to a
 * {@link WorkerPort.WorkerEventListener} the way every event source in this
 * package must: per {@link WorkerPort#submit}'s contract, a misbehaving
 * listener can never be allowed to abort the worker that is emitting events
 * to it.
 */
final class WorkerEventListeners {

    private WorkerEventListeners() {
    }

    static void safeEmit(WorkerPort.WorkerEventListener listener, WorkerEvent event) {
        try {
            listener.onWorkerEvent(event);
        } catch (RuntimeException listenerFailure) {
            // Per WorkerPort#submit's contract, a misbehaving listener must
            // never be allowed to abort the worker.
        }
    }
}
