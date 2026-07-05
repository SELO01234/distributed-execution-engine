package org.setu.core.domain;

/**
 * Identifies a single {@link TestUnit} uniquely across the whole execution,
 * independent of object identity.
 *
 * <p>Discovery adapters mint these identifiers when a test is discovered, and
 * every downstream component (scheduler, worker, aggregator) refers back to
 * the test unit by this id rather than by reference, so that results can be
 * correlated correctly across process/container boundaries.
 *
 * @param value a non-blank, adapter-defined identifier (e.g. the test's
 *              fully-qualified name, optionally suffixed with the method name)
 */
public record TestUnitId(String value) {

    public TestUnitId {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("TestUnitId value must not be null or blank");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
