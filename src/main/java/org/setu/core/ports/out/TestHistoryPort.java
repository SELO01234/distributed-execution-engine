package org.setu.core.ports.out;

import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Reads and writes historical execution-duration data for test units, backed
 * by a central, network-accessible store shared across every invocation of
 * build-runner for a given project.
 *
 * <p>Per CLAUDE.md's roadmap, "historical duration balancing" is a planned
 * scheduling strategy, and build-runner is a short-lived CLI process — one
 * process per invocation, no server loop — that may run on many different
 * machines or CI agents for the same project. History therefore cannot live
 * in-process or in a local file; it must be readable and writable across
 * independent invocations. This port exists so
 * {@code core.service.scheduling.HistoricalDurationStrategy} can consult and
 * update that history without the core taking any dependency on the concrete
 * storage technology (e.g. Postgres) — implementations under
 * {@code adapter/out} own that dependency instead.
 *
 * <p>When no history store is configured, the composition root wires in a
 * null-object implementation (see
 * {@code core.service.history.NoOpTestHistoryPort}) rather than leaving the
 * dependency absent, so callers never need to null-check this port.
 *
 * <p>{@code projectKey} scopes both operations to a single project so that
 * multiple, unrelated projects can safely share the same central store
 * without their histories colliding. It is an opaque, caller-derived
 * identifier (e.g. {@code "groupId:artifactId"}) — this port makes no
 * assumption about its shape or how it was derived.
 */
public interface TestHistoryPort {

    /**
     * Looks up the average historical execution duration for each of
     * {@code testUnitIds}, scoped to {@code projectKey}.
     *
     * <p>Only ids with at least one historical record are present in the
     * returned map — there is no fabricated default for ids with no history
     * (e.g. new tests, or a cold-start project). Callers are responsible for
     * deciding how to treat a missing id (e.g. falling back to an average of
     * what is known).
     *
     * @param projectKey   the opaque, caller-derived identifier scoping the
     *                     lookup to a single project
     * @param testUnitIds  the identifiers to look up; an id with no
     *                     historical record is simply absent from the result,
     *                     never mapped to a fabricated value
     * @return a map from test unit id to average historical duration,
     * containing only the ids that have at least one recorded execution
     */
    Map<TestUnitId, Duration> averageDurations(String projectKey, List<TestUnitId> testUnitIds);

    /**
     * Records {@code testResults} as a new batch of historical observations,
     * scoped to {@code projectKey}, so future invocations' calls to
     * {@link #averageDurations} reflect this run.
     *
     * @param projectKey  the opaque, caller-derived identifier scoping the
     *                    recorded results to a single project
     * @param testResults the results to record; an empty list is a harmless
     *                    no-op (e.g. a run that discovered no tests)
     */
    void recordResults(String projectKey, List<TestResult> testResults);
}
