package org.setu.adapter.out.docker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/**
 * Best-effort recursive delete of a temporary host directory, shared by every
 * class in this package that creates one to bind-mount into a container (or
 * as a Docker build context) and must clean it up afterward: {@link
 * DockerWorkerAdapter}'s per-worker isolated {@code target/} directory (see
 * {@code DockerWorkerAdapter#createWorkerTargetDir}) and {@link
 * DockerWorkerImageProvisioner}'s extracted build context (see {@code
 * DockerWorkerImageProvisioner#extractBuildContext}).
 *
 * <p>A failure here never affects an already-computed result; it is
 * swallowed rather than surfaced, since a leftover temp directory does not
 * affect correctness, only host disk usage.
 */
final class TempDirectoryCleanup {

    private TempDirectoryCleanup() {
    }

    /**
     * @param directory the directory to delete, or {@code null} if it was
     *                  never created, in which case this is a no-op
     */
    static void deleteRecursivelyQuietly(Path directory) {
        if (directory == null) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    // Best-effort cleanup only; a leftover temp directory does not affect correctness.
                }
            });
        } catch (IOException e) {
            // Best-effort cleanup only.
        }
    }
}
