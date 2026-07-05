package org.setu.adapter.out.docker;

import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.event.WorkerEvent;
import org.setu.core.ports.out.WorkerPort.WorkerEventListener;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

/**
 * Docker-java {@link ResultCallback} that adapts a container's live log
 * stream into {@link WorkerEvent.LogOutput} events, per CLAUDE.md's logging
 * philosophy that every log line be streamed in real time rather than
 * buffered and replayed after the fact.
 *
 * <p>Docker delivers log output as a sequence of {@link Frame}s, each holding
 * a raw byte chunk that is not guaranteed to align with line boundaries (a
 * single line can be split across frames, or a frame can carry more than one
 * line). This callback buffers a chunk's undecoded remainder ({@link #pending})
 * across {@link #onNext} calls so lines are only emitted once a full line
 * terminator has been seen, and exposes {@link #flushRemaining()} to emit
 * whatever partial line is left over once the stream ends (a final line with
 * no trailing newline would otherwise be silently dropped).
 *
 * <p>Every emitted line is also retained in a small ring buffer ({@link #tail}),
 * so that if the container's batch turns out to have failed (see
 * {@link DockerWorkerAdapter}'s class Javadoc for why this adapter cannot
 * determine per-test outcomes), the most recent log output can be attached to
 * the resulting {@link org.setu.core.domain.FailureDetail} as the only
 * concrete diagnostic evidence available without report parsing.
 *
 * <p>Per {@link org.setu.core.ports.out.WorkerPort#submit}'s contract that a
 * misbehaving listener must never abort the worker, every listener dispatch
 * here is wrapped to swallow any {@link RuntimeException} the listener
 * throws.
 */
final class DockerWorkerLogCallback extends ResultCallback.Adapter<Frame> {

    private static final int MAX_TAIL_LINES = 200;

    private final WorkerId workerId;
    private final WorkerEventListener listener;
    private final StringBuilder pending = new StringBuilder();
    private final Deque<String> tail = new ArrayDeque<>();

    DockerWorkerLogCallback(WorkerId workerId, WorkerEventListener listener) {
        this.workerId = Objects.requireNonNull(workerId, "workerId must not be null");
        this.listener = Objects.requireNonNull(listener, "listener must not be null");
    }

    @Override
    public synchronized void onNext(Frame frame) {
        pending.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
        int newlineIndex;
        while ((newlineIndex = pending.indexOf("\n")) >= 0) {
            String line = pending.substring(0, newlineIndex);
            pending.delete(0, newlineIndex + 1);
            emitLine(stripTrailingCarriageReturn(line));
        }
    }

    /**
     * Emits whatever line-fragment remains buffered with no trailing
     * newline, once the stream has ended. Must be called after the stream is
     * known to be fully drained (i.e. after {@link #awaitCompletion()} or
     * {@link #awaitCompletion(long, java.util.concurrent.TimeUnit)} returns),
     * otherwise a line still being written by the container could be flushed
     * prematurely as if it were complete.
     */
    synchronized void flushRemaining() {
        if (pending.length() > 0) {
            emitLine(stripTrailingCarriageReturn(pending.toString()));
            pending.setLength(0);
        }
    }

    /**
     * @return the most recent log lines observed, newest last, joined for
     * inclusion in a {@link org.setu.core.domain.FailureDetail}. Never
     * {@code null}; empty if no output was produced.
     */
    synchronized String tailAsText() {
        return String.join(System.lineSeparator(), tail);
    }

    private void emitLine(String line) {
        tail.addLast(line);
        if (tail.size() > MAX_TAIL_LINES) {
            tail.removeFirst();
        }
        try {
            listener.onEvent(new WorkerEvent.LogOutput(workerId, Instant.now(), line));
        } catch (RuntimeException listenerFailure) {
            // A listener must never be able to abort the worker; the log
            // line is still retained in the tail buffer above even though
            // delivery to the listener failed.
        }
    }

    private static String stripTrailingCarriageReturn(String line) {
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }
}
