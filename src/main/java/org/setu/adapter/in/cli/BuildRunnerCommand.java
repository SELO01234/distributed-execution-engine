package org.setu.adapter.in.cli;

import org.setu.core.domain.ExecutionRequest;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.exception.InsufficientCapacityException;
import org.setu.core.domain.exception.ProjectAnalysisException;
import org.setu.core.domain.exception.TestDiscoveryException;
import org.setu.core.ports.in.RunExecutionUseCase;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.Function;

/**
 * The CLI input adapter for build-runner, e.g.
 * {@code build-runner --runner=maven --path=/workspace/project}.
 *
 * <p>Per CLAUDE.md's layer mapping this class is an <b>input adapter</b>: its
 * entire job is to parse and argument-level-validate CLI input, translate it
 * into an {@link ExecutionRequest}, invoke {@link RunExecutionUseCase#run},
 * and translate the outcome into a process exit code. It contains no
 * scheduling logic and never touches an output port directly — it depends
 * only on the {@link RunExecutionUseCase} handed to it via constructor
 * injection.
 *
 * <p><b>Argument-level vs. deeper validation.</b> This class only validates
 * what can be checked from the CLI arguments alone: that {@code --path}
 * exists and is a directory, that {@code --runner} names a currently
 * supported runner, and that {@code --max-workers} is a positive integer.
 * Anything deeper — e.g. whether the directory actually contains a valid
 * Maven project — is {@code ProjectAnalysisPort}'s job behind the use case,
 * not this adapter's.
 *
 * <p><b>Design note on {@code --runner}.</b> {@link ExecutionRequest}
 * deliberately has no runner/build-tool field: which concrete output
 * adapters get wired in behind {@code ProjectAnalysisPort} and
 * {@code TestDiscoveryPort} — and which worker image a Docker-based
 * {@code WorkerPort} needs provisioned — is a composition-root concern, not
 * something the core use case branches on. This class only validates that
 * {@code --runner} names a value build-runner currently supports; once
 * argument-level validation passes, {@link #call()} passes the validated
 * runner, together with the already-validated {@code --path}, to {@link
 * #useCaseFactory}, which the composition root supplies to assemble (and, if
 * needed, provision one-time setup for — e.g. analyzing the project to pick
 * a worker image/runtime) the concrete {@link RunExecutionUseCase} for that
 * runner. This keeps adapter selection and any one-time setup work — e.g.
 * building a missing Docker worker image — out of this class entirely.
 *
 * <p><b>Exit code convention</b> (see the {@code EXIT_*} constants):
 * <ul>
 *   <li>{@value #EXIT_SUCCESS} — execution ran and every test passed on
 *       every worker.</li>
 *   <li>{@value #EXIT_TEST_FAILURE} — execution ran to completion but
 *       {@link ExecutionSummary#isSuccessful()} is {@code false} (a test
 *       failed or a worker crashed). This is an expected outcome, not an
 *       adapter-level error.</li>
 *   <li>{@value #EXIT_CONFIGURATION_ERROR} — either the CLI arguments
 *       themselves were invalid (missing/non-existent {@code --path}, an
 *       unsupported {@code --runner}, a non-positive {@code --max-workers}),
 *       or a {@link ProjectAnalysisException}/{@link TestDiscoveryException}
 *       pre-flight failure occurred before any worker started — whether
 *       thrown by {@link #useCaseFactory}'s {@code create} (e.g. while
 *       analyzing the project to pick a worker image/runtime) or by {@link
 *       RunExecutionUseCase#run} itself.</li>
 *   <li>{@value #EXIT_INTERNAL_ERROR} — {@link RunExecutionUseCase#run} threw
 *       an unexpected, undocumented {@link RuntimeException}: a tool bug, not
 *       a build outcome.</li>
 * </ul>
 *
 * <p>This class prints only what is needed to explain a pre-flight or
 * configuration failure. It never prints worker progress or execution-summary
 * contents — per CLAUDE.md, only a future console {@code ReportingPort}
 * adapter owns that output.
 *
 * <p><b>Unexpected failures.</b> Only {@link ProjectAnalysisException} and
 * {@link TestDiscoveryException} are documented pre-flight failures. Any
 * other {@link RuntimeException} escaping {@link RunExecutionUseCase#run} is
 * a tool bug, not an expected outcome, and is mapped to its own {@value
 * #EXIT_INTERNAL_ERROR} rather than being allowed to fall through to
 * picocli's default execution-exception handling — which would both print a
 * raw stack trace directly to the console (bypassing the future renderer)
 * and return exit code 1, indistinguishable from {@value #EXIT_TEST_FAILURE}
 * to any script checking the exit code.
 */
@Command(
        name = "build-runner",
        mixinStandardHelpOptions = true,
        version = "build-runner 1.0.0-SNAPSHOT",
        description = "Discovers and runs a project's tests in parallel worker containers.",
        exitCodeOnInvalidInput = BuildRunnerCommand.EXIT_CONFIGURATION_ERROR
)
public final class BuildRunnerCommand implements Callable<Integer> {

    /** Every test passed on every worker. */
    public static final int EXIT_SUCCESS = 0;

    /** Execution completed but {@link ExecutionSummary#isSuccessful()} is false. */
    public static final int EXIT_TEST_FAILURE = 1;

    /**
     * Either the CLI arguments failed argument-level validation (including
     * picocli's own parsing, e.g. a missing required option — see {@code
     * exitCodeOnInvalidInput} above, which makes that equivalence explicit
     * rather than a coincidence of picocli's defaults), or a pre-flight
     * {@link ProjectAnalysisException} or {@link TestDiscoveryException} was
     * thrown — either by {@link #useCaseFactory}'s {@code create} or by
     * {@link RunExecutionUseCase#run}.
     */
    public static final int EXIT_CONFIGURATION_ERROR = 2;

    /**
     * {@link RunExecutionUseCase#run} threw an unexpected, undocumented
     * {@link RuntimeException} — a tool bug, never an expected outcome of a
     * build (see the class-level "Unexpected failures" note).
     */
    public static final int EXIT_INTERNAL_ERROR = 3;

    private static final int DEFAULT_MAX_PARALLEL_WORKERS = 4;

    /**
     * Environment variable consulted for a worker catalog config path when
     * {@code --config} is not given, so an agent driving many invocations
     * across different projects/languages can point at the same catalog
     * file once instead of passing {@code --config} identically every time.
     */
    static final String CONFIG_ENV_VAR = "BUILD_RUNNER_CONFIG";

    private final RunExecutionUseCaseFactory useCaseFactory;

    /**
     * Looks up environment variables for resolving {@link #CONFIG_ENV_VAR};
     * injected (defaulting to {@link System#getenv(String)}) so tests can
     * supply a fake environment instead of depending on real process state.
     */
    private final Function<String, String> envLookup;

    /**
     * Injected by picocli at parse time; used only by {@link #fail(int,
     * String)} to reach the {@link CommandLine}'s configured error writer,
     * so error output can be redirected in tests via {@link
     * CommandLine#setErr} instead of global {@code System.setErr}
     * redirection.
     */
    @CommandLine.Spec
    private CommandLine.Model.CommandSpec spec;

    @Option(
            names = "--path",
            required = true,
            paramLabel = "<path>",
            description = "Root directory of the project to run against (must exist and be a directory)."
    )
    private Path path;

    @Option(
            names = "--runner",
            required = true,
            paramLabel = "<runner>",
            description = "Build tool to run tests with. Currently supported: maven."
    )
    private String runner;

    @Option(
            names = "--max-workers",
            paramLabel = "<n>",
            defaultValue = "" + DEFAULT_MAX_PARALLEL_WORKERS,
            description = "Maximum number of workers to run in parallel (default: ${DEFAULT-VALUE})."
    )
    private int maxParallelWorkers;

    @Option(
            names = "--fail-fast",
            defaultValue = "false",
            description = "Terminate remaining workers as soon as one fails, instead of letting all finish (default: ${DEFAULT-VALUE})."
    )
    private boolean failFast;

    @Option(
            names = "--config",
            paramLabel = "<path>",
            description = "Worker catalog YAML file describing per-runner worker images/resources "
                    + "(falls back to the " + CONFIG_ENV_VAR + " environment variable if omitted); "
                    + "if neither is given, the runner's bundled default worker image is used."
    )
    private Path config;

    /**
     * @param useCaseFactory builds the {@link RunExecutionUseCase} to run
     *                       against, given the validated {@code --runner}
     *                       value; invoked at most once per {@link #call()},
     *                       after argument-level validation passes. May
     *                       perform one-time setup for that runner (e.g. a
     *                       composition root provisioning a Docker worker
     *                       image); must not be {@code null}
     */
    public BuildRunnerCommand(RunExecutionUseCaseFactory useCaseFactory) {
        this(useCaseFactory, System::getenv);
    }

    /**
     * @param useCaseFactory see {@link #BuildRunnerCommand(RunExecutionUseCaseFactory)}
     * @param envLookup      resolves {@link #CONFIG_ENV_VAR}; package-private
     *                       so tests can inject a fake environment instead of
     *                       depending on real process env vars
     */
    BuildRunnerCommand(RunExecutionUseCaseFactory useCaseFactory, Function<String, String> envLookup) {
        this.useCaseFactory = Objects.requireNonNull(useCaseFactory, "useCaseFactory must not be null");
        this.envLookup = Objects.requireNonNull(envLookup, "envLookup must not be null");
    }

    /**
     * Parses {@code args} and runs a single build-runner invocation,
     * returning the process exit code per this class's documented
     * convention.
     *
     * @param useCaseFactory builds the use case to invoke, given the
     *                       validated {@code --runner} value (see the
     *                       class-level design note on {@code --runner})
     * @param args           the raw process arguments
     * @return the process exit code
     */
    public static int run(RunExecutionUseCaseFactory useCaseFactory, String... args) {
        return new CommandLine(new BuildRunnerCommand(useCaseFactory)).execute(args);
    }

    /**
     * Argument-level-validates the parsed options, resolves {@link #useCaseFactory}
     * for the validated {@code --runner}, invokes {@link RunExecutionUseCase#run},
     * and translates the outcome into an exit code.
     *
     * <p>Contains no scheduling logic: every decision here is either "is this
     * argument well-formed", "could the use case for this runner be
     * prepared", or "which exit code does this outcome map to".
     *
     * @return one of the {@code EXIT_*} constants
     */
    @Override
    public Integer call() {
        String validationError = validate();
        if (validationError != null) {
            return fail(EXIT_CONFIGURATION_ERROR, validationError);
        }

        RunExecutionUseCase runExecutionUseCase;
        try {
            runExecutionUseCase = useCaseFactory.create(runner, path, effectiveConfigPath());
        } catch (ProjectAnalysisException e) {
            return fail(EXIT_CONFIGURATION_ERROR, "pre-flight failure: " + e.getMessage());
        } catch (RuntimeException e) {
            return fail(EXIT_CONFIGURATION_ERROR, "could not prepare runner '" + runner + "': " + e.getMessage());
        }

        ExecutionRequest request = new ExecutionRequest(path, maxParallelWorkers, failFast);

        ExecutionSummary summary;
        try {
            summary = runExecutionUseCase.run(request);
        } catch (ProjectAnalysisException | TestDiscoveryException | InsufficientCapacityException e) {
            return fail(EXIT_CONFIGURATION_ERROR, "pre-flight failure: " + e.getMessage());
        } catch (RuntimeException e) {
            return fail(EXIT_INTERNAL_ERROR, "internal error: " + e.getMessage());
        }

        return summary.isSuccessful() ? EXIT_SUCCESS : EXIT_TEST_FAILURE;
    }

    /**
     * Prints {@code "build-runner: " + message} to picocli's configured
     * error writer (see {@link #spec}) and returns {@code exitCode}, so each
     * error call site in {@link #call()} can be a single {@code return
     * fail(...)} statement.
     *
     * <p>Routing through {@code spec.commandLine().getErr()} rather than
     * {@code System.err} directly means tests can redirect this output via
     * {@link CommandLine#setErr} instead of global {@code System.setErr}
     * redirection.
     *
     * @param exitCode the exit code to return, one of the {@code EXIT_*}
     *                 constants
     * @param message  the failure detail; if it does not already start with
     *                 the {@code "build-runner: "} prefix (see {@link
     *                 #validate()}, which includes it for its own messages),
     *                 that prefix is added
     * @return {@code exitCode}, unchanged, for use as {@code return
     * fail(...)}
     */
    private int fail(int exitCode, String message) {
        String formatted = message.startsWith("build-runner: ") ? message : "build-runner: " + message;
        spec.commandLine().getErr().println(formatted);
        return exitCode;
    }

    /**
     * @return a human-readable error message if any argument fails
     * argument-level validation, or {@code null} if all arguments are valid
     */
    private String validate() {
        if (path == null || !Files.isDirectory(path)) {
            return "build-runner: --path must be an existing directory: " + path;
        }
        if (!useCaseFactory.supportedRunners().contains(runner)) {
            return "build-runner: unsupported --runner '" + runner + "'. Supported runners: "
                    + useCaseFactory.supportedRunners();
        }
        if (maxParallelWorkers < 1) {
            return "build-runner: --max-workers must be at least 1, was: " + maxParallelWorkers;
        }
        Path effectiveConfig = effectiveConfigPath();
        if (effectiveConfig != null && !Files.isRegularFile(effectiveConfig)) {
            return "build-runner: --config must be an existing file: " + effectiveConfig;
        }
        return null;
    }

    /**
     * Resolves the worker catalog config path to actually use: {@code
     * --config} if given, otherwise {@link #CONFIG_ENV_VAR} if set to a
     * non-blank value, otherwise {@code null} (no catalog — the runner's
     * bundled default applies). Resolved once through this single method so
     * both {@link #validate()}'s existence check and {@link #call()}'s use
     * of the value agree on exactly the same path, whichever source it came
     * from.
     *
     * @return the effective config path, or {@code null} if none was supplied
     */
    private Path effectiveConfigPath() {
        if (config != null) {
            return config;
        }
        String envValue = envLookup.apply(CONFIG_ENV_VAR);
        return envValue != null && !envValue.isBlank() ? Path.of(envValue) : null;
    }
}
