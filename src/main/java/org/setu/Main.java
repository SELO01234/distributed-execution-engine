package org.setu;

import com.github.dockerjava.api.DockerClient;
import org.setu.adapter.in.cli.BuildRunnerCommand;
import org.setu.adapter.in.cli.RunExecutionUseCaseFactory;
import org.setu.adapter.out.config.WorkerCatalog;
import org.setu.adapter.out.config.WorkerCatalogLoader;
import org.setu.adapter.out.console.ConsoleRenderingAdapter;
import org.setu.adapter.out.docker.DockerWorkerAdapter;
import org.setu.adapter.out.docker.DockerWorkerImageProvisioner;
import org.setu.adapter.out.maven.MavenProjectAnalysisAdapter;
import org.setu.adapter.out.maven.MavenTestDiscoveryAdapter;
import org.setu.core.ports.in.RunExecutionUseCase;
import org.setu.core.ports.out.ProjectAnalysisPort;
import org.setu.core.ports.out.ReportingPort;
import org.setu.core.ports.out.TestDiscoveryPort;
import org.setu.core.ports.out.WorkerPort;
import org.setu.core.service.ExecutionOrchestrator;
import org.setu.core.service.ResultAggregator;
import org.setu.core.service.SchedulingEngine;
import org.setu.core.service.WorkerManager;
import org.setu.core.service.scheduling.EvenDistributionStrategy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

/**
 * The application's composition root.
 *
 * <p>Per CLAUDE.md's layer mapping, this is the one place allowed to know
 * about every concrete adapter and core service at once: it assembles the
 * Maven and Docker output adapters, the console reporting adapter, and the
 * core services behind a {@link RunExecutionUseCase}, then hands off to
 * {@link BuildRunnerCommand} for argument parsing, execution, and exit-code
 * translation. No other class in the codebase constructs a concrete adapter
 * or wires the core services together.
 *
 * <p>Only the Maven/Docker adapters are wired in today, matching {@link
 * BuildRunnerCommand}'s currently supported {@code --runner} values. Adding
 * a future runner means adding its adapters and selecting between them here,
 * not changing the core.
 *
 * <p>{@link BuildRunnerCommand} is given a {@link RunExecutionUseCaseFactory}
 * rather than an already-built {@link RunExecutionUseCase}, since which
 * worker image to use isn't known until {@code --runner} is parsed. The
 * factory is where {@link DockerWorkerImageProvisioner} ensures that
 * runner's worker image exists — building it from a bundled Dockerfile on
 * first use — before the {@link DockerWorkerAdapter} that depends on it is
 * even constructed. The same factory's {@link
 * RunExecutionUseCaseFactory#supportedRunners()} reports {@link
 * #SUPPORTED_RUNNERS}, the exact set of runners this composition root wires
 * up, so {@link BuildRunnerCommand}'s {@code --runner} validation can never
 * silently drift from what {@link #buildUseCase} actually supports.
 */
public final class Main {

    /**
     * Runners this composition root currently wires concrete adapters up
     * for. CLAUDE.md: "Initially targets Maven + JUnit" — extend this set,
     * and {@link #buildUseCase}, as future runners are added.
     */
    private static final Set<String> SUPPORTED_RUNNERS = Set.of("maven");

    private Main() {
    }

    public static void main(String[] args) {
        int exitCode;
        try (DockerClient dockerClient = DockerWorkerAdapter.createDefaultDockerClient()) {
            RunExecutionUseCaseFactory useCaseFactory = new RunExecutionUseCaseFactory() {
                @Override
                public RunExecutionUseCase create(String runner, Path configPath) {
                    return buildUseCase(dockerClient, runner, configPath);
                }

                @Override
                public Set<String> supportedRunners() {
                    return SUPPORTED_RUNNERS;
                }
            };
            exitCode = BuildRunnerCommand.run(useCaseFactory, args);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to close Docker client", e);
        }
        System.exit(exitCode);
    }

    /**
     * Ensures {@code runner}'s worker image is available, then assembles the
     * concrete output adapters and core services into a single
     * {@link RunExecutionUseCase}, mirroring the dependency graph documented
     * in CLAUDE.md's "High-Level Architecture" diagram.
     *
     * @param configPath a worker catalog config file to resolve {@code
     *                   runner}'s worker image/resources from (see {@link
     *                   #resolveWorkerPort}), or {@code null} to use this
     *                   runner's bundled default image, unchanged from
     *                   before this parameter existed
     */
    private static RunExecutionUseCase buildUseCase(DockerClient dockerClient, String runner, Path configPath) {
        DockerWorkerImageProvisioner provisioner = new DockerWorkerImageProvisioner(dockerClient);
        WorkerPort workerPort = resolveWorkerPort(dockerClient, provisioner, runner, configPath);

        ProjectAnalysisPort projectAnalysisPort = new MavenProjectAnalysisAdapter();
        TestDiscoveryPort testDiscoveryPort = new MavenTestDiscoveryAdapter();
        ReportingPort reportingPort = new ConsoleRenderingAdapter();

        SchedulingEngine schedulingEngine = new SchedulingEngine(new EvenDistributionStrategy());
        WorkerManager workerManager = new WorkerManager(workerPort);
        ResultAggregator resultAggregator = new ResultAggregator();

        return new ExecutionOrchestrator(
                projectAnalysisPort,
                testDiscoveryPort,
                schedulingEngine,
                workerManager,
                resultAggregator,
                reportingPort
        );
    }

    /**
     * Resolves which worker image (and, optionally, explicit resource cost)
     * to run {@code runner}'s workers from.
     *
     * <p>If {@code configPath} is given and its catalog has a default
     * runtime for {@code runner}, that entry's image is pulled from its
     * registry (rather than built from a bundled Dockerfile — no build
     * context exists for an externally-supplied image) and used, with an
     * explicit {@link org.setu.core.domain.ResourceProfile} if the entry
     * declared one. Otherwise (no config, or the catalog doesn't cover this
     * runner) falls back to exactly today's behavior: the bundled worker
     * image, built on first use, with cost derived from its Docker labels.
     */
    private static WorkerPort resolveWorkerPort(
            DockerClient dockerClient, DockerWorkerImageProvisioner provisioner, String runner, Path configPath
    ) {
        if (configPath != null) {
            WorkerCatalogLoader catalogLoader = new WorkerCatalogLoader();
            WorkerCatalog catalog = catalogLoader.load(configPath);
            Optional<WorkerCatalogLoader.ResolvedRuntime> resolved = catalogLoader.resolveDefault(
                    catalog,
                    runner,
                    DockerWorkerAdapter.DEFAULT_PER_WORKER_CPU_CORES,
                    DockerWorkerAdapter.DEFAULT_PER_WORKER_MEMORY_MB * 1024L * 1024L);
            if (resolved.isPresent()) {
                WorkerCatalogLoader.ResolvedRuntime runtime = resolved.get();
                provisioner.ensurePullableImageAvailable(runtime.image());
                return runtime.resourceProfile() != null
                        ? new DockerWorkerAdapter(dockerClient, runtime.image(), runtime.resourceProfile())
                        : new DockerWorkerAdapter(dockerClient, runtime.image());
            }
        }
        provisioner.ensureImageAvailable(runner);
        return new DockerWorkerAdapter(dockerClient, DockerWorkerImageProvisioner.imageTagFor(runner));
    }
}
