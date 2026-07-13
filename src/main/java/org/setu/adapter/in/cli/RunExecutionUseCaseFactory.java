package org.setu.adapter.in.cli;

import org.setu.core.ports.in.RunExecutionUseCase;

import java.nio.file.Path;
import java.util.Set;

/**
 * Builds the {@link RunExecutionUseCase} for a validated {@code --runner}
 * value, and reports which runner names it knows how to build one for.
 *
 * <p>Supplied by the composition root ({@code Main}) to {@link
 * BuildRunnerCommand}, keeping {@link BuildRunnerCommand}'s argument-level
 * {@code --runner} validation (see {@link BuildRunnerCommand#validate()})
 * anchored to the same set of runners the composition root actually wires
 * up, rather than a separately maintained constant that could silently drift
 * from it.
 */
@FunctionalInterface
public interface RunExecutionUseCaseFactory {

    /**
     * Builds (and performs any one-time setup for) the {@link
     * RunExecutionUseCase} for the given, already-validated {@code runner}.
     *
     * @param runner      a value already confirmed to be in {@link
     *                    #supportedRunners()}
     * @param projectPath the project root to analyze in order to pick this
     *                    runner's worker image/runtime (e.g. detecting the
     *                    project's Java version), already confirmed by the
     *                    caller to exist and be a directory
     * @param configPath  the worker catalog config file to resolve this
     *                    runner's worker image/resources from (see {@code
     *                    org.setu.adapter.out.config.WorkerCatalogLoader}), or
     *                    {@code null} if none was supplied — in which case the
     *                    implementation falls back to its own default
     *                    behavior (e.g. a bundled worker image)
     * @return the use case to invoke for this runner
     */
    RunExecutionUseCase create(String runner, Path projectPath, Path configPath);

    /**
     * @return the {@code --runner} values this factory can build a use case
     * for. {@link BuildRunnerCommand} validates {@code --runner} against
     * this set before ever calling {@link #create(String, Path, Path)}.
     */
    default Set<String> supportedRunners() {
        return Set.of();
    }
}
