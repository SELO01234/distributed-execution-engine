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

    /**
     * Collapses a possibly method-level id down to its class-level id.
     *
     * <p>As documented on {@link #value}, an id may optionally carry a
     * {@code #methodName} suffix — the shape produced by {@link
     * TestUnit#qualifiedName()} for method-level units. History and
     * scheduling (see {@code core.service.scheduling.HistoricalDurationStrategy})
     * operate purely at class granularity: a {@link TestUnit}'s id, as minted
     * by discovery, is always class-level. But {@code TestResult}s recorded
     * from a real worker run are frequently reported at method granularity
     * instead — one result per test method, for granular console detail —
     * so before such results can be looked up or recorded against a
     * class-level id, they must first be collapsed back down with this
     * method.
     *
     * @return this id unchanged if it carries no {@code #method} suffix,
     * otherwise a new {@code TestUnitId} containing only the part before
     * the first {@code '#'}
     */
    public TestUnitId classLevelId() {
        int hashIndex = value.indexOf('#');
        return hashIndex < 0 ? this : new TestUnitId(value.substring(0, hashIndex));
    }

    @Override
    public String toString() {
        return value;
    }
}
