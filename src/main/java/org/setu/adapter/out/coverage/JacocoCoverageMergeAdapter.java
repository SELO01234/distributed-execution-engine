package org.setu.adapter.out.coverage;

import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.IBundleCoverage;
import org.jacoco.core.tools.ExecFileLoader;
import org.jacoco.report.IReportVisitor;
import org.jacoco.report.ISourceFileLocator;
import org.jacoco.report.xml.XMLFormatter;
import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.exception.CoverageMergeException;
import org.setu.core.ports.out.CoverageMergePort;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * {@link CoverageMergePort} adapter that merges the raw JaCoCo {@code .exec}
 * data every worker produced into the single XML coverage report a plain
 * sequential {@code mvn jacoco:report} would have produced, using JaCoCo's
 * own Java API directly rather than shelling out to its Maven plugin (which
 * is deliberately never declared as a build plugin of this project itself —
 * see {@code run-tests.sh} and the {@code jacoco.version} comment in {@code
 * pom.xml} for why).
 *
 * <p>This is exactly what the {@code jacoco:merge} + {@code jacoco:report}
 * Maven goals do internally, reimplemented against the library directly so
 * this project never needs Maven installed (or even present) on the machine
 * running build-runner itself: {@link ExecFileLoader} accumulates every
 * staged {@code .exec} file into one merged {@code ExecutionDataStore} +
 * {@code SessionInfoStore} (§{@link #loadAll}); {@link Analyzer} correlates
 * that merged execution data against the canonical compiled classes
 * directory to build an {@link IBundleCoverage} (§{@link #analyze}); and
 * {@link XMLFormatter} renders that bundle to disk (§{@link #writeXmlReport}).
 *
 * <p><b>No source view.</b> The merged report is written without a real
 * {@link ISourceFileLocator} (see {@link #NO_SOURCE_LOCATOR}) — every {@code
 * .java} source file this project's worker containers compiled from is
 * discarded along with their bind-mounted, read-only mounts once a run ends,
 * so no source tree is available centrally to attach line-by-line source
 * text to the report. Per-line/per-instruction/per-branch coverage counters
 * are computed from compiled bytecode's own embedded debug info and are
 * therefore unaffected: only an XML/HTML report's optional "highlighted
 * source" view would be missing, and this adapter only ever produces the XML
 * format (see {@link #merge}'s Javadoc on {@link CoverageMergePort}), which
 * has no such view to begin with.
 */
public final class JacocoCoverageMergeAdapter implements CoverageMergePort {

    private static final String MERGED_REPORT_FORMAT = CoverageReportFormats.JACOCO_XML;
    private static final String REPORT_RELATIVE_PATH = "target/site/jacoco/jacoco.xml";
    private static final String CLASS_FILE_SUFFIX = ".class";

    /**
     * A {@link ISourceFileLocator} that never resolves a source file — see
     * this class's Javadoc "No source view" section for why this is a
     * deliberate, safe simplification rather than a missing feature.
     */
    private static final ISourceFileLocator NO_SOURCE_LOCATOR = new ISourceFileLocator() {
        @Override
        public Reader getSourceFile(String packageName, String fileName) {
            return null;
        }

        @Override
        public int getTabWidth() {
            return 4;
        }
    };

    /**
     * {@inheritDoc}
     *
     * @throws CoverageMergeException {@inheritDoc}
     */
    @Override
    public Optional<CoverageReportReference> merge(
            List<CoverageReportReference> rawReports, Path classesDirectory, Path projectRoot
    ) {
        Objects.requireNonNull(rawReports, "rawReports must not be null");
        Objects.requireNonNull(classesDirectory, "classesDirectory must not be null");
        Objects.requireNonNull(projectRoot, "projectRoot must not be null");

        if (rawReports.isEmpty()) {
            return Optional.empty();
        }
        if (!hasAnyCompiledClass(classesDirectory)) {
            // rawReports is non-empty here (the case above already handled
            // "nothing to clean up"), so whatever was already staged for this
            // merge attempt must still be cleaned up even though no merge is
            // actually performed — otherwise every staged raw .exec temp file
            // leaks permanently whenever a run's classes directory ends up
            // missing or empty. See cleanupStagedExecFiles's Javadoc.
            cleanupStagedExecFiles(rawReports);
            return Optional.empty();
        }

        try {
            ExecFileLoader execFileLoader = loadAll(rawReports);
            IBundleCoverage bundle = analyze(execFileLoader, classesDirectory, projectRoot);
            Path reportPath = projectRoot.resolve(REPORT_RELATIVE_PATH);
            writeXmlReport(execFileLoader, bundle, reportPath);
            return Optional.of(new CoverageReportReference(reportPath, MERGED_REPORT_FORMAT));
        } catch (IOException e) {
            throw new CoverageMergeException(
                    "failed to merge " + rawReports.size() + " staged coverage report(s) for project "
                            + projectRoot, e);
        } finally {
            // Runs on every path out of this try — a successful merge, an
            // IOException translated into CoverageMergeException above, or an
            // uncaught CoverageMergeException thrown by loadAll's own format
            // validation — so a failed merge attempt never leaks every staged
            // raw .exec temp file the way only cleaning up on the success
            // path used to.
            cleanupStagedExecFiles(rawReports);
        }
    }

    /**
     * Loads and accumulates every staged {@code .exec} file into a single
     * {@link ExecFileLoader} — precisely what the {@code jacoco:merge} goal
     * does internally, one {@link ExecFileLoader#load(java.io.File)} call per
     * file.
     *
     * <p>Validates each {@code rawReport}'s {@link CoverageReportReference#format()}
     * before attempting to load it: this port's contract (see {@link
     * CoverageMergePort#merge}) is that every element of {@code rawReports} is
     * a {@value CoverageReportFormats#JACOCO_EXEC} reference, but nothing
     * previously checked that at the boundary — a reference of any other
     * format (e.g. one produced by a bug elsewhere passing a report of the
     * merged {@value CoverageReportFormats#JACOCO_XML} format back in) would
     * previously have been handed straight to {@link ExecFileLoader#load},
     * which either throws its own unrelated, harder-to-diagnose I/O error or,
     * worse, silently accepts a file that happens to still be valid JaCoCo
     * exec-format bytes despite being logically the wrong report.
     *
     * @throws CoverageMergeException if any element's format is not
     *                                 {@value CoverageReportFormats#JACOCO_EXEC}
     */
    private static ExecFileLoader loadAll(List<CoverageReportReference> rawReports) throws IOException {
        ExecFileLoader execFileLoader = new ExecFileLoader();
        for (CoverageReportReference rawReport : rawReports) {
            if (!CoverageReportFormats.JACOCO_EXEC.equals(rawReport.format())) {
                throw new CoverageMergeException(
                        "expected every raw coverage report to have format \"" + CoverageReportFormats.JACOCO_EXEC
                                + "\" but " + rawReport.location() + " declared \"" + rawReport.format() + "\"");
            }
            execFileLoader.load(rawReport.location().toFile());
        }
        return execFileLoader;
    }

    /**
     * Analyzes {@code classesDirectory} against the already-merged execution
     * data, producing one {@link IBundleCoverage} named after the project
     * root's directory name (purely cosmetic — the bundle name appears in
     * the rendered report but does not affect its counters).
     */
    private static IBundleCoverage analyze(
            ExecFileLoader execFileLoader, Path classesDirectory, Path projectRoot
    ) throws IOException {
        CoverageBuilder coverageBuilder = new CoverageBuilder();
        Analyzer analyzer = new Analyzer(execFileLoader.getExecutionDataStore(), coverageBuilder);
        analyzer.analyzeAll(classesDirectory.toFile());
        String bundleName = Optional.ofNullable(projectRoot.getFileName())
                .map(Path::toString)
                .orElse("build-runner");
        return coverageBuilder.getBundle(bundleName);
    }

    /**
     * Writes {@code bundle} as a JaCoCo XML report to {@code reportPath},
     * creating parent directories as needed — the same {@code
     * target/site/jacoco/jacoco.xml} path a plain sequential {@code mvn
     * jacoco:report} produces (see {@link CoverageMergePort#merge}'s
     * Javadoc).
     */
    private static void writeXmlReport(ExecFileLoader execFileLoader, IBundleCoverage bundle, Path reportPath)
            throws IOException {
        Files.createDirectories(reportPath.getParent());
        try (OutputStream rawOutput = Files.newOutputStream(reportPath);
             OutputStream output = new BufferedOutputStream(rawOutput)) {
            XMLFormatter formatter = new XMLFormatter();
            IReportVisitor visitor = formatter.createVisitor(output);
            visitor.visitInfo(
                    execFileLoader.getSessionInfoStore().getInfos(),
                    execFileLoader.getExecutionDataStore().getContents());
            visitor.visitBundle(bundle, NO_SOURCE_LOCATOR);
            visitor.visitEnd();
        }
    }

    /**
     * @return {@code true} if {@code classesDirectory} exists and contains at
     * least one {@code .class} file anywhere beneath it — a directory that
     * exists but is empty (or contains only non-class files, e.g. resources)
     * is treated the same as a missing one: there is genuinely nothing to
     * analyze coverage against.
     */
    private static boolean hasAnyCompiledClass(Path classesDirectory) {
        if (!Files.isDirectory(classesDirectory)) {
            return false;
        }
        try (Stream<Path> paths = Files.walk(classesDirectory)) {
            return paths.anyMatch(path -> path.toString().endsWith(CLASS_FILE_SUFFIX) && Files.isRegularFile(path));
        } catch (IOException | UncheckedIOException e) {
            // Treat an unreadable classes directory the same as a missing
            // one: per this port's contract, "nothing to merge" is not an
            // error, and a merge that later genuinely fails to read it
            // surfaces its own IOException from analyzeAll instead.
            return false;
        }
    }

    /**
     * Best-effort deletion of the staged raw {@code .exec} files (not the
     * canonical classes directory, which is deliberately left alone — it has
     * no per-run cleanup owner and removing it here would be surprising to
     * any other consumer that might run this adapter again against the same
     * staged data).
     *
     * <p>Called unconditionally once a {@link #merge} attempt concludes —
     * whether it produced a merged report, failed with a {@link
     * CoverageMergeException}, or was skipped entirely because {@code
     * classesDirectory} had nothing to analyze — never only on the success
     * path, so a failed or skipped merge can never permanently leak every
     * staged raw {@code .exec} temp file. A failure here does not affect an
     * already-written, already-returned merged report.
     */
    private static void cleanupStagedExecFiles(List<CoverageReportReference> rawReports) {
        for (CoverageReportReference rawReport : rawReports) {
            try {
                Files.deleteIfExists(rawReport.location());
            } catch (IOException e) {
                // Best-effort cleanup only; a leftover staged .exec file does
                // not affect the merge that has already completed.
            }
        }
    }
}
