package org.setu.core.domain;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * The outcome of executing a single {@link TestUnit}.
 *
 * <p>Invariant: {@link #failure()} is present if and only if {@link #outcome()}
 * is {@link TestOutcome#FAILED}. This keeps the model from ever representing
 * a contradictory state (e.g. a passed test carrying error detail).
 *
 * @param testUnitId the identifier of the test unit this result belongs to
 * @param outcome    the result category
 * @param duration   how long the test took to run; never negative
 * @param failure    error detail, required when {@code outcome == FAILED},
 *                   and {@code null} otherwise
 */
public record TestResult(TestUnitId testUnitId, TestOutcome outcome, Duration duration, FailureDetail failure) {

    public TestResult {
        Objects.requireNonNull(testUnitId, "testUnitId must not be null");
        Objects.requireNonNull(outcome, "outcome must not be null");
        Objects.requireNonNull(duration, "duration must not be null");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
        boolean hasFailure = failure != null;
        boolean isFailedOutcome = outcome == TestOutcome.FAILED;
        if (hasFailure != isFailedOutcome) {
            throw new IllegalArgumentException(
                    "failure must be present if and only if outcome is FAILED");
        }
    }

    public static TestResult passed(TestUnitId testUnitId, Duration duration) {
        return new TestResult(testUnitId, TestOutcome.PASSED, duration, null);
    }

    public static TestResult failed(TestUnitId testUnitId, Duration duration, FailureDetail failure) {
        return new TestResult(testUnitId, TestOutcome.FAILED, duration, Objects.requireNonNull(failure, "failure must not be null"));
    }

    public static TestResult skipped(TestUnitId testUnitId) {
        return new TestResult(testUnitId, TestOutcome.SKIPPED, Duration.ZERO, null);
    }

    /**
     * @return {@code true} if this test failed
     */
    public boolean isFailure() {
        return outcome == TestOutcome.FAILED;
    }

    /**
     * @return the failure detail, if this test failed
     */
    public Optional<FailureDetail> failureDetail() {
        return Optional.ofNullable(failure);
    }
}
