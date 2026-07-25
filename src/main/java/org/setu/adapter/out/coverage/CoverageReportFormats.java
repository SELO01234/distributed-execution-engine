package org.setu.adapter.out.coverage;

import org.setu.core.domain.CoverageReportReference;

/**
 * The two {@link CoverageReportReference#format()} string identifiers this
 * feature ever produces or consumes: {@value #JACOCO_EXEC} for a worker's raw,
 * per-worker staged {@code .exec} data, and {@value #JACOCO_XML} for the
 * single merged report {@link JacocoCoverageMergeAdapter} writes.
 *
 * <p>These would ideally live as {@code public static final} constants on
 * {@link CoverageReportReference} itself, right next to the field they
 * identify — but core domain classes are out of scope for this adapter-only
 * change (see the task that introduced this class), so they are collected
 * here instead as the single source of truth for both {@link
 * JacocoCoverageMergeAdapter} (which produces {@value #JACOCO_XML} and
 * validates that every incoming raw report declares {@value #JACOCO_EXEC})
 * and {@code org.setu.adapter.out.docker.CoverageArtifactStaging} (which
 * produces the raw {@value #JACOCO_EXEC} references in the first place) —
 * replacing what were previously two independently hardcoded {@code
 * "jacoco-exec"} string literals in those two classes.
 */
public final class CoverageReportFormats {

    /** Format identifier for a worker's raw, unmerged JaCoCo execution data. */
    public static final String JACOCO_EXEC = "jacoco-exec";

    /** Format identifier for the single, merged JaCoCo XML report. */
    public static final String JACOCO_XML = "jacoco-xml";

    private CoverageReportFormats() {
    }
}
