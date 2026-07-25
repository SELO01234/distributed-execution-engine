package org.setu.core.ports.out;

import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.exception.CoverageMergeException;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Merges the raw, per-worker coverage data collected across an entire
 * execution into a single coverage report.
 *
 * <p>Per CLAUDE.md, coverage merging is a {@code Result Aggregator}
 * responsibility, but the actual merge — reading JaCoCo's binary {@code
 * .exec} format, correlating it against compiled class files, and rendering
 * a report — is inescapably tied to the JaCoCo tooling itself. This port
 * exists so the {@code ResultAggregator} service can trigger that work
 * without the core taking any dependency on JaCoCo's libraries;
 * implementations (adapters under {@code adapter/out}) own that dependency
 * instead.
 *
 * <p><b>Canonical compiled-classes directory.</b> {@code ResultAggregator}
 * always passes its {@code COVERAGE_CLASSES_DIRECTORY} constant, resolved
 * against the project root, as {@code classesDirectory} below — i.e.
 * {@code <projectRoot>/target/build-runner/coverage-classes}. This is the
 * single location every worker is expected to stage a copy of its compiled
 * classes into (e.g. via a bind mount or a copy-out step) before the merge
 * is triggered; an implementation of this port never needs to guess or
 * discover the location itself, and any adapter staging classes for merging
 * must write to exactly this path so the two sides agree without either one
 * depending on the other.
 */
public interface CoverageMergePort {

    /**
     * Merges {@code rawReports} — one or more {@code "jacoco-exec"} {@link
     * CoverageReportReference}s, each pointing to a worker's staged,
     * persistent {@code .exec} file — into a single {@code "jacoco-xml"}
     * report, using {@code classesDirectory} to correlate recorded execution
     * data against the compiled class files it covers.
     *
     * <p>The merged report is written under {@code projectRoot}'s own {@code
     * target/} tree, at {@code target/site/jacoco/jacoco.xml} — the same
     * location a plain sequential {@code mvn jacoco:report} would use — so
     * that any tooling a caller already points at that conventional path
     * (e.g. a CI coverage-upload step) keeps working unchanged.
     *
     * @param rawReports      the raw per-worker exec-data references to
     *                        merge, each pointing to a file that is staged
     *                        and persistent — not one that lived inside a
     *                        worker's own temporary directory that may
     *                        already have been deleted by the time this is
     *                        called. Callers are expected to only invoke this
     *                        method when the list is non-empty (a project
     *                        that produced no coverage data has nothing to
     *                        merge), but an implementation must still treat
     *                        an empty list defensively by returning {@link
     *                        Optional#empty()} rather than failing.
     * @param classesDirectory the canonical directory containing the
     *                        compiled classes the merged report should cover
     *                        (see the class-level javadoc for the exact
     *                        convention). If this directory does not exist
     *                        or contains no classes — e.g. every worker
     *                        crashed before compilation completed —
     *                        implementations must return {@link
     *                        Optional#empty()} rather than throwing, since a
     *                        merge is genuinely not possible, not merely
     *                        failed.
     * @param projectRoot     the root directory of the project under test,
     *                        used only to locate where the merged report
     *                        should be written
     * @return a reference to the single merged {@code "jacoco-xml"} report,
     * or {@link Optional#empty()} if there was nothing to merge (an empty
     * {@code rawReports}, or a missing/empty {@code classesDirectory})
     * @throws CoverageMergeException if a merge was genuinely attempted
     *                                 (non-empty input, existing classes
     *                                 directory) but failed — e.g. a
     *                                 corrupt {@code .exec} file, or an I/O
     *                                 failure writing the merged report
     */
    Optional<CoverageReportReference> merge(
            List<CoverageReportReference> rawReports,
            Path classesDirectory,
            Path projectRoot
    );
}
