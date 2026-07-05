package org.setu.core.ports.out;

import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.exception.ProjectAnalysisException;

import java.nio.file.Path;

/**
 * Detects a project's build tool, validates its structure, and collects the
 * metadata needed for test discovery and execution.
 *
 * <p>Implementations are build-tool-specific adapters (initially Maven), but
 * this port itself stays agnostic so the core can be extended to new build
 * tools without changing any service that depends on it.
 *
 * <p>Per CLAUDE.md, an implementation must <b>never execute tests</b> — its
 * responsibility ends at analysis.
 */
public interface ProjectAnalysisPort {

    /**
     * Analyzes the project rooted at {@code projectPath}.
     *
     * @param projectPath the root directory of the project to analyze
     * @return metadata describing the detected project
     * @throws ProjectAnalysisException if the project's build tool cannot be
     *                                  detected or its structure is invalid
     */
    ProjectMetadata analyze(Path projectPath);
}
