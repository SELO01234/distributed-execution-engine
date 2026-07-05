package org.setu.core.domain.exception;

/**
 * Signals that a {@link org.setu.core.ports.out.TestDiscoveryPort} could not
 * discover the project's test units (e.g. the build tool's test index is
 * corrupt or unreadable).
 *
 * <p>This is a pre-flight failure, occurring before any worker has been
 * started. A project that is analyzed successfully but genuinely contains no
 * tests is not an error and must be represented by an empty discovery
 * result, not this exception. See {@link ProjectAnalysisException} for the
 * broader rationale on why pre-flight failures are thrown rather than
 * collected.
 */
public class TestDiscoveryException extends RuntimeException {

    public TestDiscoveryException(String message) {
        super(message);
    }

    public TestDiscoveryException(String message, Throwable cause) {
        super(message, cause);
    }
}
