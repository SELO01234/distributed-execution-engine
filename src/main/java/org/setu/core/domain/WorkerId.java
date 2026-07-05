package org.setu.core.domain;

/**
 * Identifies a single worker instance uniquely across the whole execution,
 * independent of object identity.
 *
 * <p>Used to tag every {@link org.setu.core.domain.event.WorkerEvent} and the
 * final {@link WorkerResult} so that logs and results can be attributed to
 * the correct worker, as required by the project's logging philosophy
 * (every log line must be associated with a worker identifier).
 *
 * @param value a non-blank, worker-manager-defined identifier (e.g. {@code "worker-1"})
 */
public record WorkerId(String value) {

    public WorkerId {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("WorkerId value must not be null or blank");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
