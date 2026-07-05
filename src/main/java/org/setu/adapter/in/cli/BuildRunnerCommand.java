package org.setu.adapter.in.cli;

import org.setu.core.domain.ExecutionRequest;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.exception.ProjectAnalysisException;
import org.setu.core.domain.exception.TestDiscoveryException;
import org.setu.core.ports.in.RunExecutionUseCase;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;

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
 * adapters (Maven, etc.) get wired in behind {@code ProjectAnalysisPort} and
 * {@code TestDiscoveryPort} is a composition-root concern, not something the
 * core use case branches on. Today, no output adapters exist yet, so this
 * class is constructed with an already-assembled {@link RunExecutionUseCase}
 * and never constructs or selects an adapter itself. The {@code --runner}
 * flag is validated here purely at the CLI boundary — so users get an
 * immediate, clear error for a value build-runner does not yet support —
 * but its value is not otherwise threaded anywhere. <b>This is the seam</b>
 * where a future composition root, once concrete Maven/Docker/console
 * adapters exist, will read {@code --runner} to decide which adapters to
 * assemble into the {@code RunExecutionUseCase} passed to this class's
 * constructor.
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
 *       or {@link RunExecutionUseCase#run} threw a {@link
 *       ProjectAnalysisException}/{@link TestDiscoveryException} pre-flight
 *       failure before any worker started.</li>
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
     * rather than a coincidence of picocli's defaults), or {@link
     * RunExecutionUseCase#run} threw a pre-flight {@link ProjectAnalysisException}
     * or {@link TestDiscoveryException}.
     */
    public static final int EXIT_CONFIGURATION_ERROR = 2;

    /**
     * {@link RunExecutionUseCase#run} threw an unexpected, undocumented
     * {@link RuntimeException} — a tool bug, never an expected outcome of a
     * build (see the class-level "Unexpected failures" note).
     */
    public static final int EXIT_INTERNAL_ERROR = 3;

    /**
     * Runners currently supported by build-runner. CLAUDE.md: "Initially
     * targets Maven + JUnit" — extend this set as future runners are added.
     */
    private static final Set<String> SUPPORTED_RUNNERS = Set.of("maven");

    private static final int DEFAULT_MAX_PARALLEL_WORKERS = 4;

    private final RunExecutionUseCase runExecutionUseCase;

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

    /**
     * @param runExecutionUseCase the already-assembled use case this adapter
     *                            delegates every invocation to; must not be
     *                            {@code null}
     */
    public BuildRunnerCommand(RunExecutionUseCase runExecutionUseCase) {
        this.runExecutionUseCase = Objects.requireNonNull(runExecutionUseCase, "runExecutionUseCase must not be null");
    }

    /**
     * Parses {@code args} and runs a single build-runner invocation against
     * {@code runExecutionUseCase}, returning the process exit code per this
     * class's documented convention.
     *
     * <p>This is the seam a future composition root will call once concrete
     * output adapters exist to assemble a real {@link RunExecutionUseCase}
     * (see the class-level design note on {@code --runner}); it is not wired
     * into {@code Main} yet.
     *
     * @param runExecutionUseCase the use case to invoke
     * @param args                the raw process arguments
     * @return the process exit code
     */
    public static int run(RunExecutionUseCase runExecutionUseCase, String... args) {
        return new CommandLine(new BuildRunnerCommand(runExecutionUseCase)).execute(args);
    }

    /**
     * Argument-level-validates the parsed options, invokes {@link
     * RunExecutionUseCase#run}, and translates the outcome into an exit code.
     *
     * <p>Contains no scheduling logic: every decision here is either "is this
     * argument well-formed" or "which exit code does this outcome map to".
     *
     * @return one of the {@code EXIT_*} constants
     */
    @Override
    public Integer call() {
        String validationError = validate();
        if (validationError != null) {
            System.err.println(validationError);
            return EXIT_CONFIGURATION_ERROR;
        }

        ExecutionRequest request = new ExecutionRequest(path, maxParallelWorkers, failFast);

        ExecutionSummary summary;
        try {
            summary = runExecutionUseCase.run(request);
        } catch (ProjectAnalysisException | TestDiscoveryException e) {
            System.err.println("build-runner: pre-flight failure: " + e.getMessage());
            return EXIT_CONFIGURATION_ERROR;
        } catch (RuntimeException e) {
            System.err.println("build-runner: internal error: " + e.getMessage());
            return EXIT_INTERNAL_ERROR;
        }

        return summary.isSuccessful() ? EXIT_SUCCESS : EXIT_TEST_FAILURE;
    }

    /**
     * @return a human-readable error message if any argument fails
     * argument-level validation, or {@code null} if all arguments are valid
     */
    private String validate() {
        if (path == null || !Files.isDirectory(path)) {
            return "build-runner: --path must be an existing directory: " + path;
        }
        if (!SUPPORTED_RUNNERS.contains(runner)) {
            return "build-runner: unsupported --runner '" + runner + "'. Supported runners: " + SUPPORTED_RUNNERS;
        }
        if (maxParallelWorkers < 1) {
            return "build-runner: --max-workers must be at least 1, was: " + maxParallelWorkers;
        }
        return null;
    }
}
