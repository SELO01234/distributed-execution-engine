package org.setu.core.domain;

/**
 * The result category of a single executed {@link TestUnit}, following the
 * canonical JUnit outcomes.
 */
public enum TestOutcome {

    /** The test ran and all assertions succeeded. */
    PASSED,

    /** The test ran and failed, either via an assertion or an uncaught exception. */
    FAILED,

    /** The test did not run (e.g. disabled, or aborted by a precondition). */
    SKIPPED
}
