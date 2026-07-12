package org.setu.adapter.out.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.setu.core.domain.ResourceProfile;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Parses an externally-supplied worker catalog YAML file (see
 * {@link WorkerCatalog}) and resolves, for a given {@code --runner} type,
 * which image and resource profile its workers should use.
 *
 * <p>Stateless and side-effect-free beyond reading the given file: holds no
 * reference to a {@code DockerClient} or any other adapter state, unlike
 * {@code DockerWorkerImageProvisioner}, which owns a Docker daemon
 * connection's lifecycle. Callers (the composition root) are expected to
 * construct one per invocation as needed.
 */
public final class WorkerCatalogLoader {

    private final ObjectMapper objectMapper;

    public WorkerCatalogLoader() {
        this.objectMapper = new ObjectMapper(new YAMLFactory())
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /**
     * @param configPath the catalog file to read
     * @return the parsed catalog
     * @throws WorkerCatalogException if the file cannot be read or is not
     *                                 valid YAML matching {@link WorkerCatalog}'s shape
     */
    public WorkerCatalog load(Path configPath) {
        Objects.requireNonNull(configPath, "configPath must not be null");
        WorkerCatalog catalog;
        try {
            catalog = objectMapper.readValue(configPath.toFile(), WorkerCatalog.class);
        } catch (IOException e) {
            throw new WorkerCatalogException(
                    "failed to read/parse worker catalog file '" + configPath + "': " + e.getMessage(), e);
        }
        if (catalog == null) {
            throw new WorkerCatalogException("worker catalog file '" + configPath + "' is empty");
        }
        return catalog;
    }

    /**
     * Selects the default runtime for {@code runnerType} within
     * {@code catalog}, per the following rules:
     * <ul>
     *   <li>no matching {@link RunnerCatalogEntry}, or one with an empty
     *       {@code runtimes} list — {@link Optional#empty()}, not an error:
     *       a shared catalog legitimately need not cover every runner type</li>
     *   <li>more than one runtime marked {@code default: true} — {@link
     *       WorkerCatalogException} (ambiguous)</li>
     *   <li>none marked default and more than one runtime — {@link
     *       WorkerCatalogException} (no default to fall back on)</li>
     *   <li>none marked default and exactly one runtime — that runtime is
     *       treated as the implicit default</li>
     *   <li>the selected runtime has a blank/missing {@code image} — {@link
     *       WorkerCatalogException}</li>
     * </ul>
     * {@code cpuCores}/{@code memory} on the selected runtime are optional
     * independently of each other: if neither is present, the returned
     * {@link ResolvedRuntime#resourceProfile()} is {@code null} (defer
     * entirely to the worker image's own Docker labels); if only one is
     * present, the other is filled from the caller-supplied {@code
     * defaultCpuCores}/{@code defaultMemoryBytes}.
     *
     * @param catalog           the parsed catalog to select from
     * @param runnerType        the validated {@code --runner} value to match
     *                          against each entry's {@link
     *                          RunnerCatalogEntry#type()}, exact
     *                          (case-sensitive) match only
     * @param defaultCpuCores   the CPU core count to fall back to when a
     *                          selected runtime supplies {@code memory} but
     *                          not {@code cpu_cores}
     * @param defaultMemoryBytes the memory (in bytes) to fall back to when a
     *                          selected runtime supplies {@code cpu_cores}
     *                          but not {@code memory}
     * @return the resolved image/resources, or empty if the catalog does not
     * cover {@code runnerType}
     */
    public Optional<ResolvedRuntime> resolveDefault(
            WorkerCatalog catalog, String runnerType, int defaultCpuCores, long defaultMemoryBytes
    ) {
        Objects.requireNonNull(catalog, "catalog must not be null");
        Objects.requireNonNull(runnerType, "runnerType must not be null");

        Optional<RunnerCatalogEntry> matchingRunner = catalog.runners().stream()
                .filter(entry -> runnerType.equals(entry.type()))
                .findFirst();
        if (matchingRunner.isEmpty()) {
            return Optional.empty();
        }
        List<RuntimeCatalogEntry> runtimes = matchingRunner.get().runtimes();
        if (runtimes.isEmpty()) {
            return Optional.empty();
        }

        RuntimeCatalogEntry selected = selectDefault(runnerType, runtimes);
        return Optional.of(toResolvedRuntime(runnerType, selected, defaultCpuCores, defaultMemoryBytes));
    }

    private RuntimeCatalogEntry selectDefault(String runnerType, List<RuntimeCatalogEntry> runtimes) {
        List<RuntimeCatalogEntry> markedDefault = runtimes.stream().filter(RuntimeCatalogEntry::isDefault).toList();
        if (markedDefault.size() > 1) {
            throw new WorkerCatalogException(
                    "worker catalog has multiple runtimes marked 'default: true' for runner '" + runnerType + "'");
        }
        if (markedDefault.size() == 1) {
            return markedDefault.get(0);
        }
        if (runtimes.size() == 1) {
            return runtimes.get(0);
        }
        throw new WorkerCatalogException(
                "worker catalog has no default runtime for runner '" + runnerType
                        + "'; mark exactly one runtime entry with 'default: true'");
    }

    private ResolvedRuntime toResolvedRuntime(
            String runnerType, RuntimeCatalogEntry entry, int defaultCpuCores, long defaultMemoryBytes
    ) {
        if (entry.image() == null || entry.image().isBlank()) {
            throw new WorkerCatalogException(
                    "worker catalog's selected runtime for runner '" + runnerType + "' has no image");
        }
        return new ResolvedRuntime(entry.image(), resolveResourceProfile(entry, defaultCpuCores, defaultMemoryBytes));
    }

    private ResourceProfile resolveResourceProfile(RuntimeCatalogEntry entry, int defaultCpuCores, long defaultMemoryBytes) {
        if (entry.cpuCores() == null && entry.memory() == null) {
            return null;
        }
        int cpuCores = entry.cpuCores() != null
                ? entry.cpuCores()
                : defaultCpuCores;
        long memoryBytes = entry.memory() != null
                ? MemoryQuantityParser.parseBytes(entry.memory())
                : defaultMemoryBytes;
        try {
            return new ResourceProfile(cpuCores, memoryBytes);
        } catch (IllegalArgumentException e) {
            throw new WorkerCatalogException("worker catalog runtime has an invalid resource profile: " + e.getMessage(), e);
        }
    }

    /**
     * The resolved worker configuration for one runner type: which image to
     * run workers from, and (optionally) an explicit resource cost override.
     *
     * @param image           the worker image to use
     * @param resourceProfile an explicit per-worker resource cost, or {@code
     *                        null} to defer to the image's own Docker labels
     */
    public record ResolvedRuntime(String image, ResourceProfile resourceProfile) {
    }
}
