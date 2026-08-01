package org.setu;

import com.github.dockerjava.api.DockerClient;
import org.setu.adapter.in.cli.BuildRunnerCommand;
import org.setu.adapter.in.cli.RunExecutionUseCaseFactory;
import org.setu.adapter.out.config.HistoryDatabaseConfig;
import org.setu.adapter.out.config.WorkerCatalog;
import org.setu.adapter.out.config.WorkerCatalogLoader;
import org.setu.adapter.out.console.ConsoleRenderingAdapter;
import org.setu.adapter.out.coverage.JacocoCoverageMergeAdapter;
import org.setu.adapter.out.docker.DockerWorkerAdapter;
import org.setu.adapter.out.docker.DockerWorkerImageProvisioner;
import org.setu.adapter.out.history.PostgresTestHistoryAdapter;
import org.setu.adapter.out.maven.MavenProjectAnalysisAdapter;
import org.setu.adapter.out.maven.MavenTestDiscoveryAdapter;
import org.setu.core.domain.ProjectMetadata;
import org.setu.core.ports.in.RunExecutionUseCase;
import org.setu.core.ports.out.CoverageMergePort;
import org.setu.core.ports.out.ProjectAnalysisPort;
import org.setu.core.ports.out.ReportingPort;
import org.setu.core.ports.out.TestDiscoveryPort;
import org.setu.core.ports.out.TestHistoryPort;
import org.setu.core.ports.out.WorkerPort;
import org.setu.core.service.ExecutionOrchestrator;
import org.setu.core.service.ResultAggregator;
import org.setu.core.service.SchedulingEngine;
import org.setu.core.service.WorkerManager;
import org.setu.core.service.history.NoOpTestHistoryPort;
import org.setu.core.service.scheduling.EvenDistributionStrategy;
import org.setu.core.service.scheduling.HistoricalDurationStrategy;
import org.setu.core.service.scheduling.SchedulingStrategy;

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
 * worker image to use isn't known until {@code --runner} is parsed — nor,
 * for picking the right Java version, until the project at {@code --path}
 * has been analyzed. {@link #buildUseCase} analyzes the project first (fast,
 * local, and fails the whole invocation fast if the project is invalid,
 * before any Docker work happens), then uses its detected Java version (if
 * any) to steer {@link #resolveWorkerPort} — matching a worker-catalog
 * runtime by version if {@code --config} was given, or selecting which
 * Java-version build of the bundled image to use otherwise. The {@link
 * DockerWorkerImageProvisioner} ensures that runner/version pair's worker
 * image exists — building it from a bundled Dockerfile on first use, or
 * pulling an externally-supplied one — before the {@link DockerWorkerAdapter}
 * that depends on it is even constructed. The same factory's {@link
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

    /**
     * Key {@link MavenProjectAnalysisAdapter} stores a project's detected
     * Java major version under within {@link ProjectMetadata#attributes()},
     * e.g. {@code "17"}; absent if none could be detected.
     */
    private static final String JAVA_VERSION_ATTRIBUTE = "javaVersion";

    private Main() {
    }

    public static void main(String[] args) {
        int exitCode;
        try (DockerClient dockerClient = DockerWorkerAdapter.createDefaultDockerClient()) {
            RunExecutionUseCaseFactory useCaseFactory = new RunExecutionUseCaseFactory() {
                @Override
                public RunExecutionUseCase create(String runner, Path projectPath, Path configPath) {
                    return buildUseCase(dockerClient, runner, projectPath, configPath);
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
     * Analyzes the project at {@code projectPath}, ensures {@code runner}'s
     * worker image is available for its detected Java version, then
     * assembles the concrete output adapters and core services into a single
     * {@link RunExecutionUseCase}, mirroring the dependency graph documented
     * in CLAUDE.md's "High-Level Architecture" diagram.
     *
     * <p>The {@link ProjectAnalysisPort#analyze} call here is deliberately
     * separate from — and happens before — the one {@link ExecutionOrchestrator}
     * performs later as part of the actual run: a local {@code pom.xml} parse
     * is cheap and side-effect-free, and calling it twice keeps this
     * composition-root concern (which image to use) decoupled from the core
     * execution flow's own use of project metadata, without having to thread
     * a pre-computed {@link ProjectMetadata} through {@link
     * ExecutionOrchestrator}'s constructor.
     *
     * @param projectPath the project to analyze; must already be confirmed
     *                    to exist by the caller (see {@link
     *                    RunExecutionUseCaseFactory#create})
     * @param configPath  a worker catalog config file to resolve {@code
     *                    runner}'s worker image/resources from (see {@link
     *                    #resolveWorkerPort}) and, independently, this run's
     *                    history database from (see {@link
     *                    #resolveSchedulingComponents}), or {@code null} to
     *                    use this runner's bundled default image and even
     *                    distribution scheduling
     * @throws org.setu.core.domain.exception.ProjectAnalysisException if
     *                    {@code projectPath} is not a valid Maven project
     */
    private static RunExecutionUseCase buildUseCase(
            DockerClient dockerClient, String runner, Path projectPath, Path configPath
    ) {
        DockerWorkerImageProvisioner provisioner = new DockerWorkerImageProvisioner(dockerClient);

        ProjectAnalysisPort projectAnalysisPort = new MavenProjectAnalysisAdapter();
        ProjectMetadata projectMetadata = projectAnalysisPort.analyze(projectPath);
        String detectedJavaVersion = projectMetadata.attributes().get(JAVA_VERSION_ATTRIBUTE);

        // Loaded once and reused by both resolveWorkerPort (worker image/
        // resources) and resolveSchedulingComponents (history DB, if any) —
        // the two are unrelated slices of the same catalog file, so parsing
        // it twice would be pure waste, not decoupling.
        WorkerCatalog catalog = configPath != null ? new WorkerCatalogLoader().load(configPath) : null;

        WorkerPort workerPort = resolveWorkerPort(dockerClient, provisioner, runner, detectedJavaVersion, catalog);

        TestDiscoveryPort testDiscoveryPort = new MavenTestDiscoveryAdapter();
        ReportingPort reportingPort = new ConsoleRenderingAdapter();

        SchedulingComponents schedulingComponents = resolveSchedulingComponents(catalog);
        SchedulingEngine schedulingEngine = new SchedulingEngine(schedulingComponents.strategy());
        WorkerManager workerManager = new WorkerManager(workerPort);
        CoverageMergePort coverageMergePort = new JacocoCoverageMergeAdapter();
        ResultAggregator resultAggregator = new ResultAggregator(coverageMergePort);

        return new ExecutionOrchestrator(
                projectAnalysisPort,
                testDiscoveryPort,
                schedulingEngine,
                workerManager,
                resultAggregator,
                reportingPort,
                schedulingComponents.testHistoryPort()
        );
    }

    /**
     * The {@link SchedulingStrategy} and {@link TestHistoryPort} this
     * composition root wires together — always as a matched pair (see
     * {@link #resolveSchedulingComponents}), so {@link ExecutionOrchestrator}
     * can never end up with a {@link HistoricalDurationStrategy} whose
     * {@link TestHistoryPort} is a {@link NoOpTestHistoryPort}, or vice versa.
     */
    private record SchedulingComponents(SchedulingStrategy strategy, TestHistoryPort testHistoryPort) {
    }

    /**
     * Selects the scheduling strategy (and its matching {@link TestHistoryPort})
     * this run should use, based solely on whether {@code catalog} declares a
     * {@code history} block — never on anything project-specific, since which
     * strategy to run is a composition-root/config concern, while the
     * per-project {@code projectKey} that scopes a historical lookup is
     * derived later, per run, inside {@link ExecutionOrchestrator}.
     *
     * <p>When {@code history} is configured, {@link PostgresTestHistoryAdapter}'s
     * constructor itself verifies connectivity and initializes its schema —
     * so an unreachable or misconfigured database fails this call immediately,
     * before any test is discovered or run, exactly like a bad worker catalog
     * already fails {@link #resolveWorkerPort} today. There is deliberately no
     * fallback-with-a-warning path here: a configured-but-broken history DB is
     * a configuration error, not a degraded-mode condition.
     *
     * @param catalog the loaded worker catalog, or {@code null} if no
     *                {@code --config} was supplied at all (in which case there
     *                is by definition no {@code history} block either)
     * @return the strategy/port pair to wire into this run's
     * {@link SchedulingEngine} and {@link ExecutionOrchestrator}
     */
    private static SchedulingComponents resolveSchedulingComponents(WorkerCatalog catalog) {
        HistoryDatabaseConfig historyConfig = catalog != null ? catalog.history() : null;
        if (historyConfig == null) {
            return new SchedulingComponents(new EvenDistributionStrategy(), new NoOpTestHistoryPort());
        }
        TestHistoryPort testHistoryPort = new PostgresTestHistoryAdapter(historyConfig);
        return new SchedulingComponents(new HistoricalDurationStrategy(testHistoryPort), testHistoryPort);
    }

    /**
     * Resolves which worker image (and, optionally, explicit resource cost)
     * to run {@code runner}'s workers from.
     *
     * <p>If {@code catalog} is given and covers {@code runner}, {@link
     * WorkerCatalogLoader#resolveForJavaVersion} selects a runtime whose
     * declared {@code version} matches {@code detectedJavaVersion} in
     * preference to the catalog's {@code default} flag, falling back to the
     * catalog's marked default when nothing matches (or no version was
     * detected) — that entry's image is pulled from its registry (rather
     * than built from a bundled Dockerfile — no build context exists for an
     * externally-supplied image) and used, with an explicit {@link
     * org.setu.core.domain.ResourceProfile} if the entry declared one.
     * Otherwise (no catalog, or the catalog doesn't cover this runner) falls
     * back to the bundled worker image, built for {@code detectedJavaVersion}
     * (or {@link DockerWorkerImageProvisioner#DEFAULT_JAVA_VERSION} if none
     * was detected) on first use, with cost derived from its Docker labels.
     *
     * @param catalog the already-loaded worker catalog (see {@link
     *                #buildUseCase}), or {@code null} if no {@code --config}
     *                was supplied
     */
    private static WorkerPort resolveWorkerPort(
            DockerClient dockerClient, DockerWorkerImageProvisioner provisioner, String runner,
            String detectedJavaVersion, WorkerCatalog catalog
    ) {
        if (catalog != null) {
            WorkerCatalogLoader catalogLoader = new WorkerCatalogLoader();
            Optional<WorkerCatalogLoader.ResolvedRuntime> resolved = catalogLoader.resolveForJavaVersion(
                    catalog,
                    runner,
                    detectedJavaVersion,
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
        String javaVersion = detectedJavaVersion != null
                ? detectedJavaVersion
                : DockerWorkerImageProvisioner.DEFAULT_JAVA_VERSION;
        provisioner.ensureImageAvailable(runner, javaVersion);
        return new DockerWorkerAdapter(dockerClient, DockerWorkerImageProvisioner.imageTagFor(runner, javaVersion));
    }
}
