package org.setu.adapter.in.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.setu.core.domain.BatchId;
import org.setu.core.domain.ExecutionRequest;
import org.setu.core.domain.ExecutionSummary;
import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.WorkerId;
import org.setu.core.domain.WorkerResult;
import org.setu.core.domain.exception.InsufficientCapacityException;
import org.setu.core.domain.exception.ProjectAnalysisException;
import org.setu.core.domain.exception.TestDiscoveryException;
import org.setu.core.ports.in.RunExecutionUseCase;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link BuildRunnerCommand}, exercising it purely through
 * picocli's {@link CommandLine} against a {@link FakeRunExecutionUseCase} —
 * no real {@code RunExecutionUseCase} implementation exists yet, so this is
 * the adapter's only reachable contract in isolation.
 */
class BuildRunnerCommandTest {

    @TempDir
    Path projectDir;

    @Test
    void validInvocationBuildsRequestAndReturnsSuccessOnSuccessfulSummary(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        useCase.summaryToReturn = successfulSummary();

        int exitCode = execute(useCase, "--path=" + path, "--runner=maven", "--max-workers=3");

        assertEquals(BuildRunnerCommand.EXIT_SUCCESS, exitCode);
        assertTrue(useCase.invoked);
        assertEquals(new ExecutionRequest(path, 3, false), useCase.lastRequest);
    }

    @Test
    void failFastFlagIsMappedOntoTheExecutionRequest(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        useCase.summaryToReturn = successfulSummary();

        execute(useCase, "--path=" + path, "--runner=maven", "--fail-fast");

        assertTrue(useCase.lastRequest.failFast());
        assertEquals(4, useCase.lastRequest.maxParallelWorkers());
    }

    @Test
    void returnsTestFailureExitCodeWhenSummaryIsUnsuccessfulWithoutUseCaseThrowing(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        useCase.summaryToReturn = unsuccessfulSummary();

        int exitCode = execute(useCase, "--path=" + path, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_TEST_FAILURE, exitCode);
        assertTrue(useCase.invoked);
    }

    @Test
    void missingPathIsRejectedBeforeTheUseCaseIsInvoked() {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();

        int exitCode = execute(useCase, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        assertFalse(useCase.invoked);
    }

    @Test
    void nonExistentPathIsRejectedBeforeTheUseCaseIsInvoked(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        Path missing = path.resolve("does-not-exist");

        int exitCode = execute(useCase, "--path=" + missing, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        assertFalse(useCase.invoked);
    }

    @Test
    void pathThatIsAFileRatherThanADirectoryIsRejectedBeforeTheUseCaseIsInvoked() throws Exception {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        Path file = java.nio.file.Files.createFile(projectDir.resolve("not-a-directory.txt"));

        int exitCode = execute(useCase, "--path=" + file, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        assertFalse(useCase.invoked);
    }

    @Test
    void unsupportedRunnerIsRejectedBeforeTheUseCaseIsInvoked(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();

        int exitCode = execute(useCase, "--path=" + path, "--runner=gradle");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        assertFalse(useCase.invoked);
    }

    @Test
    void nonPositiveMaxWorkersIsRejectedBeforeTheUseCaseIsInvoked(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();

        int exitCode = execute(useCase, "--path=" + path, "--runner=maven", "--max-workers=0");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        assertFalse(useCase.invoked);
    }

    @Test
    void negativeMaxWorkersIsRejectedBeforeTheUseCaseIsInvoked(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();

        int exitCode = execute(useCase, "--path=" + path, "--runner=maven", "--max-workers=-1");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        assertFalse(useCase.invoked);
    }

    @Test
    void projectAnalysisExceptionIsMappedToConfigurationErrorExitCode(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        useCase.exceptionToThrow = new ProjectAnalysisException("could not detect build tool");

        int exitCode = execute(useCase, "--path=" + path, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        assertTrue(useCase.invoked);
    }

    @Test
    void testDiscoveryExceptionIsMappedToConfigurationErrorExitCode(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        useCase.exceptionToThrow = new TestDiscoveryException("corrupt test index");

        int exitCode = execute(useCase, "--path=" + path, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        assertTrue(useCase.invoked);
    }

    @Test
    void insufficientCapacityExceptionIsMappedToConfigurationErrorExitCode(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        useCase.exceptionToThrow = new InsufficientCapacityException("requested 8 workers but only 3 available");

        int exitCode = execute(useCase, "--path=" + path, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        assertTrue(useCase.invoked);
    }

    @Test
    void unexpectedRuntimeExceptionIsMappedToInternalErrorExitCodeNotTestFailure(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        useCase.exceptionToThrow = new IllegalStateException("scheduler bug: negative batch count");

        int exitCode = execute(useCase, "--path=" + path, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_INTERNAL_ERROR, exitCode);
        assertTrue(useCase.invoked);
    }

    @Test
    void useCaseFactoryReceivesTheValidatedRunner(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        useCase.summaryToReturn = successfulSummary();
        List<String> runnersSeen = new ArrayList<>();

        int exitCode = BuildRunnerCommand.run(factory(runner -> {
            runnersSeen.add(runner);
            return useCase;
        }), "--path=" + path, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_SUCCESS, exitCode);
        assertEquals(List.of("maven"), runnersSeen);
    }

    @Test
    void factoryFailureIsMappedToConfigurationErrorWithoutInvokingAnyUseCase(@TempDir Path path) {
        int exitCode = BuildRunnerCommand.run(factory(runner -> {
            throw new IllegalStateException("failed to build worker image");
        }), "--path=" + path, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
    }

    @Test
    void unsupportedRunnerValidationIsAnchoredToTheFactorysSupportedRunners(@TempDir Path path) {
        FakeRunExecutionUseCase useCase = new FakeRunExecutionUseCase();
        useCase.summaryToReturn = successfulSummary();
        // A factory that only supports "gradle" — proves --runner validation
        // reads useCaseFactory.supportedRunners() rather than a static set
        // baked into BuildRunnerCommand, so the two can never silently drift.
        RunExecutionUseCaseFactory gradleOnly = factory(runner -> useCase, Set.of("gradle"));

        int exitCodeForMaven = BuildRunnerCommand.run(gradleOnly, "--path=" + path, "--runner=maven");
        int exitCodeForGradle = BuildRunnerCommand.run(gradleOnly, "--path=" + path, "--runner=gradle");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCodeForMaven);
        assertEquals(BuildRunnerCommand.EXIT_SUCCESS, exitCodeForGradle);
    }

    @Test
    void errorMessagesAreWrittenThroughPicoclisInjectedErrWriter(@TempDir Path path) {
        StringWriter errOutput = new StringWriter();
        CommandLine commandLine = new CommandLine(new BuildRunnerCommand(factory(runner -> new FakeRunExecutionUseCase())));
        commandLine.setErr(new PrintWriter(errOutput));

        int exitCode = commandLine.execute("--path=" + path, "--runner=gradle");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        String printed = errOutput.toString();
        assertTrue(printed.contains("build-runner: unsupported --runner 'gradle'"), printed);
        // Must not double the "build-runner: " prefix, since validate()'s
        // own message already includes it.
        assertFalse(printed.contains("build-runner: build-runner: "), printed);
    }

    @Test
    void factoryFailureMessageIsWrittenThroughPicoclisInjectedErrWriterWithoutDoublePrefix(@TempDir Path path) {
        StringWriter errOutput = new StringWriter();
        CommandLine commandLine = new CommandLine(new BuildRunnerCommand(factory(runner -> {
            throw new IllegalStateException("failed to build worker image");
        })));
        commandLine.setErr(new PrintWriter(errOutput));

        int exitCode = commandLine.execute("--path=" + path, "--runner=maven");

        assertEquals(BuildRunnerCommand.EXIT_CONFIGURATION_ERROR, exitCode);
        String printed = errOutput.toString();
        assertTrue(printed.contains("build-runner: could not prepare runner 'maven': failed to build worker image"), printed);
        assertFalse(printed.contains("build-runner: build-runner: "), printed);
    }

    private static int execute(RunExecutionUseCase useCase, String... args) {
        return BuildRunnerCommand.run(factory(runner -> useCase), args);
    }

    /**
     * Builds a {@link RunExecutionUseCaseFactory} backed by {@code create},
     * reporting {@code "maven"} as its only supported runner — matching
     * {@code Main}'s current composition-root wiring — unless overridden via
     * {@link #factory(Function, Set)}.
     */
    private static RunExecutionUseCaseFactory factory(Function<String, RunExecutionUseCase> create) {
        return factory(create, Set.of("maven"));
    }

    private static RunExecutionUseCaseFactory factory(Function<String, RunExecutionUseCase> create, Set<String> supportedRunners) {
        return new RunExecutionUseCaseFactory() {
            @Override
            public RunExecutionUseCase create(String runner) {
                return create.apply(runner);
            }

            @Override
            public Set<String> supportedRunners() {
                return supportedRunners;
            }
        };
    }

    private static ExecutionSummary successfulSummary() {
        Instant now = Instant.now();
        return new ExecutionSummary(List.of(), now, now);
    }

    private static ExecutionSummary unsuccessfulSummary() {
        Instant now = Instant.now();
        WorkerResult crashed = WorkerResult.crashed(
                new WorkerId("worker-1"),
                new BatchId("batch-1"),
                List.of(),
                Duration.ofSeconds(1),
                new FailureDetail("java.lang.OutOfMemoryError", "container OOM", null)
        );
        return new ExecutionSummary(List.of(crashed), now, now.plusSeconds(1));
    }

    /**
     * A hand-written fake rather than a mock, matching the style already
     * used for the other functional-interface ports in this codebase (see
     * {@code ExecutionOrchestratorTest}): it records whether it was invoked
     * and with what request, and can be configured to return a canned
     * summary or throw a pre-flight exception.
     */
    private static final class FakeRunExecutionUseCase implements RunExecutionUseCase {
        private boolean invoked;
        private ExecutionRequest lastRequest;
        private ExecutionSummary summaryToReturn;
        private RuntimeException exceptionToThrow;

        @Override
        public ExecutionSummary run(ExecutionRequest request) {
            invoked = true;
            lastRequest = request;
            if (exceptionToThrow != null) {
                throw exceptionToThrow;
            }
            return summaryToReturn;
        }
    }
}
