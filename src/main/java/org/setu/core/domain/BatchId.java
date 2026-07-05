package org.setu.core.domain;

/**
 * Identifies a single {@link ExecutionBatch} uniquely across the whole
 * execution, independent of object identity.
 *
 * <p>The scheduling engine assigns a {@code BatchId} when it groups
 * {@link TestUnit}s together; the worker manager and worker adapters use it
 * to correlate a running worker with the batch it was assigned.
 *
 * @param value a non-blank, scheduler-defined identifier
 */
public record BatchId(String value) {

    public BatchId {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("BatchId value must not be null or blank");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
