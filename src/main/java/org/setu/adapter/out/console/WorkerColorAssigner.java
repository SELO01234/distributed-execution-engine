package org.setu.adapter.out.console;

import org.setu.core.domain.WorkerId;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Assigns a stable ANSI color to each {@link WorkerId}, round-robin from a
 * palette shuffled once per instance.
 *
 * <p>Colors are assigned the first time each worker id is seen, round-robin
 * from a fixed palette shuffled once per assigner instance (so which color a
 * given worker gets varies run to run, without ever handing two co-running
 * workers in the same run the same color unless there are more workers than
 * palette entries).
 *
 * <p><b>Thread-safety:</b> {@link #colorFor} may be called concurrently for
 * different (or the same) worker ids; {@link Map#computeIfAbsent} guarantees
 * the palette index is only ever consumed once per worker even under
 * concurrent calls for the same new worker id.
 */
final class WorkerColorAssigner {

    private final List<String> shuffledPalette;
    private final Map<WorkerId, String> workerColors = new ConcurrentHashMap<>();
    private final AtomicInteger nextPaletteIndex = new AtomicInteger();

    /**
     * Creates an assigner over a shuffled copy of {@code palette}, leaving
     * the given list itself untouched.
     *
     * @param palette the ANSI color codes to assign from, in the order the
     *                caller declares them; this instance shuffles its own
     *                copy so assignment order varies run to run
     */
    WorkerColorAssigner(List<String> palette) {
        List<String> shuffled = new ArrayList<>(palette);
        Collections.shuffle(shuffled);
        this.shuffledPalette = List.copyOf(shuffled);
    }

    /**
     * Returns the ANSI color code assigned to {@code workerId}, assigning one
     * the first time this worker is seen. Assignment is round-robin over the
     * shuffled palette via {@link #nextPaletteIndex}, wrapping around
     * (reusing colors) once there are more distinct workers than palette
     * entries.
     */
    String colorFor(WorkerId workerId) {
        return workerColors.computeIfAbsent(workerId,
                id -> shuffledPalette.get(nextPaletteIndex.getAndIncrement() % shuffledPalette.size()));
    }
}
