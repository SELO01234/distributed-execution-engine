package org.setu.adapter.out.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * One runner type's entry within a {@link WorkerCatalog}, e.g. {@code maven}
 * or a future {@code go}/{@code cpp}.
 *
 * <p>{@code type} is matched exactly (case-sensitive) against a validated
 * {@code --runner} value by {@link WorkerCatalogLoader#resolveDefault} and
 * {@link WorkerCatalogLoader#resolveForJavaVersion}. A
 * catalog may freely describe runner types this build of {@code build-runner}
 * has no adapter for yet — such entries are simply never selected, since
 * {@code --runner} is validated against the composition root's supported set
 * before a catalog is ever consulted.
 *
 * @param type     the runner type this entry applies to, e.g. {@code "maven"}
 * @param language the language this runner type builds, e.g. {@code "java"};
 *                 kept distinct from {@code type} since they are not always
 *                 1:1 (a future {@code gradle} runner could back either Java
 *                 or Kotlin)
 * @param runtimes the available runtime versions for this runner type; never
 *                 {@code null}, empty if the entry declares none
 */
public record RunnerCatalogEntry(
        @JsonProperty("type") String type,
        @JsonProperty("language") String language,
        @JsonProperty("runtimes") List<RuntimeCatalogEntry> runtimes) {

    @JsonCreator
    public RunnerCatalogEntry {
        runtimes = runtimes != null ? List.copyOf(runtimes) : List.of();
    }
}
