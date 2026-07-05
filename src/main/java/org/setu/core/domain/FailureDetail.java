package org.setu.core.domain;

/**
 * Describes an error, shared by both test-level failures ({@link TestResult})
 * and worker-level infrastructure failures ({@link WorkerResult} and
 * {@link org.setu.core.domain.event.WorkerEvent.Failure}).
 *
 * @param type       the originating exception's type name, or {@code null}
 *                   if not applicable (e.g. a container crash with no
 *                   captured exception)
 * @param message    a human-readable description of the failure; required
 * @param stackTrace the captured stack trace as text, or {@code null} if
 *                   unavailable
 */
public record FailureDetail(String type, String message, String stackTrace) {

    public FailureDetail {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message must not be null or blank");
        }
    }
}
