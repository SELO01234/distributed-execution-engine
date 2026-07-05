package org.setu.core.ports.out;

import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.exception.TestDiscoveryException;

import java.util.List;

/**
 * Discovers the executable {@link TestUnit}s of a project, producing a
 * normalized list independent of the underlying build tool.
 *
 * <p>Implementations are build-tool-specific adapters (initially targeting
 * Maven + JUnit), but this port itself must stay agnostic to any single
 * build tool so the system can be extended to others later. Discovery is
 * strictly separate from scheduling: this port only reports what tests
 * exist, never how they should be grouped or run.
 */
public interface TestDiscoveryPort {

    /**
     * Discovers every test unit belonging to the analyzed project.
     *
     * @param projectMetadata the metadata previously collected by a
     *                        {@link ProjectAnalysisPort}
     * @return the discovered test units, in adapter-defined order; an empty
     * list if the project genuinely contains no tests (not an error)
     * @throws TestDiscoveryException if the project's test index cannot be
     *                                read or parsed
     */
    List<TestUnit> discoverTests(ProjectMetadata projectMetadata);
}
