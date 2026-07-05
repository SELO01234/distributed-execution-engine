package org.setu.core.domain;

import java.nio.file.Path;
import java.util.Objects;

/**
 * The validated configuration for a single build-runner invocation, as
 * assembled by the CLI (or any future input adapter) and handed to
 * {@link org.setu.core.ports.in.RunExecutionUseCase}.
 *
 * <p>Deliberately does not carry a "runner"/build-tool selector: which
 * concrete {@link org.setu.core.ports.out.ProjectAnalysisPort} and
 * {@link org.setu.core.ports.out.TestDiscoveryPort} implementations are in
 * play is a composition-root wiring concern (e.g. the CLI selects the Maven
 * adapters for {@code --runner=maven}), not something the core use case
 * needs to branch on. The core only ever talks to whichever port
 * implementation was injected.
 *
 * @param projectPath        the root directory of the project to build,
 *                            already validated to exist by the calling adapter
 * @param maxParallelWorkers the upper bound on how many workers may run
 *                            concurrently; must be at least 1
 * @param failFast            when {@code true}, the first worker failure
 *                            (crash or failed test) terminates remaining
 *                            in-flight workers instead of letting them run
 *                            to completion; when {@code false} (the default
 *                            via {@link #of}), all workers are allowed to
 *                            finish and every failure is collected
 */
public record ExecutionRequest(Path projectPath, int maxParallelWorkers, boolean failFast) {

    public ExecutionRequest {
        Objects.requireNonNull(projectPath, "projectPath must not be null");
        if (maxParallelWorkers < 1) {
            throw new IllegalArgumentException("maxParallelWorkers must be at least 1");
        }
    }

    /**
     * Creates a request with fail-fast disabled, matching CLAUDE.md's default
     * error-handling rule that worker failures must not immediately
     * terminate the entire execution unless explicitly configured to do so.
     */
    public static ExecutionRequest of(Path projectPath, int maxParallelWorkers) {
        return new ExecutionRequest(projectPath, maxParallelWorkers, false);
    }
}
