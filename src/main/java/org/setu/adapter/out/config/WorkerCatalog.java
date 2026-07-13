package org.setu.adapter.out.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * The root of a worker catalog YAML file: an externally-supplied,
 * organization-owned document (never bundled in the jar, never expected to
 * be committed to a project repository) describing, for one or more
 * {@code --runner} types at once, which worker image and resources to use.
 *
 * <p>A single catalog is expected to be handed to every {@code build-runner}
 * invocation regardless of which project or language it happens to be
 * building — see {@link WorkerCatalogLoader#resolveDefault} and {@link
 * WorkerCatalogLoader#resolveForJavaVersion} for how one {@code --runner}
 * value (optionally paired with a detected Java version) selects the
 * relevant slice of it. Deserialized
 * directly from YAML by {@link WorkerCatalogLoader}; annotated explicitly
 * (rather than relying on javac's {@code -parameters} flag, which this
 * project's compiler configuration does not enable) so record binding works
 * regardless of compiler settings.
 *
 * @param runners the runner types this catalog describes; never {@code null},
 *                empty if the file declares none
 */
public record WorkerCatalog(@JsonProperty("runners") List<RunnerCatalogEntry> runners) {

    @JsonCreator
    public WorkerCatalog {
        runners = runners != null ? List.copyOf(runners) : List.of();
    }
}
