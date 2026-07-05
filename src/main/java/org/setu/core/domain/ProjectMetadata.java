package org.setu.core.domain;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Execution-relevant metadata collected by a {@link org.setu.core.ports.out.ProjectAnalysisPort}
 * about the project under build, prior to any test discovery or execution.
 *
 * @param projectPath the root directory of the analyzed project
 * @param buildTool   an adapter-defined identifier of the detected build tool
 *                    (e.g. {@code "maven"}); required
 * @param modules     the project's build modules, identified by their
 *                    adapter-defined module path or name; empty for a
 *                    single-module project
 * @param attributes  a free-form bag of additional metadata the analyzing
 *                    adapter chose to collect (e.g. detected JDK version),
 *                    kept generic so the port stays extensible across build
 *                    tools without core needing to know their specifics
 */
public record ProjectMetadata(
        Path projectPath,
        String buildTool,
        List<String> modules,
        Map<String, String> attributes
) {

    public ProjectMetadata {
        Objects.requireNonNull(projectPath, "projectPath must not be null");
        if (buildTool == null || buildTool.isBlank()) {
            throw new IllegalArgumentException("buildTool must not be null or blank");
        }
        modules = modules == null ? List.of() : List.copyOf(modules);
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    /**
     * Creates metadata for a single-module project with no additional
     * attributes.
     */
    public static ProjectMetadata of(Path projectPath, String buildTool) {
        return new ProjectMetadata(projectPath, buildTool, List.of(), Map.of());
    }

    /**
     * @return {@code true} if the project is composed of more than one build module
     */
    public boolean isMultiModule() {
        return !modules.isEmpty();
    }
}
