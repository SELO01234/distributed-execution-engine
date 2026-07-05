package org.setu.core.domain;

import java.nio.file.Path;

/**
 * A pointer to a coverage report produced by a worker while executing a
 * batch, to be merged by the result aggregator.
 *
 * <p>This is a reference only — the domain does not read, parse, or merge
 * the report content itself; that responsibility belongs to an output
 * adapter reached through a future reporting port.
 *
 * @param location the file-system location of the report
 * @param format    the report format identifier (e.g. {@code "jacoco-xml"})
 */
public record CoverageReportReference(Path location, String format) {

    public CoverageReportReference {
        if (location == null) {
            throw new IllegalArgumentException("location must not be null");
        }
        if (format == null || format.isBlank()) {
            throw new IllegalArgumentException("format must not be null or blank");
        }
    }
}
