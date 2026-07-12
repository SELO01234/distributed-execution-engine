package org.setu.adapter.out.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * One selectable runtime version within a {@link RunnerCatalogEntry}, e.g.
 * Java 21 backed by a specific registry image.
 *
 * <p>{@code version} is descriptive metadata only in the current selection
 * logic — {@link WorkerCatalogLoader#resolveDefault} always picks the entry
 * marked {@link #isDefault}, never by matching {@code version} against a
 * project's detected language version. It is kept in the schema now so a
 * future explicit-version-override flag does not require a schema change.
 *
 * <p>{@code cpuCores}/{@code memory} are independently optional: a catalog
 * author may specify neither (defer entirely to the worker image's own
 * Docker labels), one (the other is filled from {@code DockerWorkerAdapter}'s
 * documented per-worker defaults), or both.
 *
 * @param version   descriptive runtime version label, e.g. {@code "21"};
 *                  reserved for future use, see above
 * @param image     the fully-qualified worker image (registry/repo:tag) to
 *                  run this runtime's workers from; required — a blank or
 *                  missing value on the entry actually selected is a
 *                  validation error
 * @param cpuCores  the CPU cores to allocate per worker, or {@code null} to
 *                  use the default
 * @param memory    the memory to allocate per worker, as a {@code Ki}/{@code
 *                  Mi}/{@code Gi}/{@code Ti}-suffixed quantity or a plain
 *                  byte count (see {@link MemoryQuantityParser}), or {@code
 *                  null} to use the default
 * @param isDefault whether this is the runtime selected when its parent
 *                  {@link RunnerCatalogEntry} is chosen; YAML key is {@code
 *                  default}, a Java reserved word, hence the field rename
 */
public record RuntimeCatalogEntry(
        @JsonProperty("version") String version,
        @JsonProperty("image") String image,
        @JsonProperty("cpu_cores") Integer cpuCores,
        @JsonProperty("memory") String memory,
        @JsonProperty("default") boolean isDefault) {

    @JsonCreator
    public RuntimeCatalogEntry {
    }
}
