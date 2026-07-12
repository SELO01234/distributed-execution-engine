package org.setu.core.domain;

/**
 * A quantity of compute resources expressed along the two dimensions that
 * determine how many workers a host can run: CPU and memory.
 *
 * <p>This type is deliberately generic and used for two distinct purposes
 * depending on context:
 * <ol>
 *     <li>the total resource capacity a given execution technology's host or
 *     daemon currently has available to run worker containers (see
 *     {@link org.setu.core.ports.out.WorkerPort#describeAvailableCapacity()}),
 *     and</li>
 *     <li>the estimated resource footprint a single worker is expected to
 *     consume (see {@link org.setu.core.ports.out.WorkerPort#describePerWorkerCost()}).</li>
 * </ol>
 * Comparing the two lets a pre-flight capacity check compute how many
 * workers a host can actually support before any are started, without this
 * type itself knowing anything about that check or about any particular
 * execution technology.
 *
 * @param cpuCores    the number of CPU cores; must be at least 1
 * @param memoryBytes the amount of memory, in bytes; must be at least 1
 */
public record ResourceProfile(int cpuCores, long memoryBytes) {

    public ResourceProfile {
        if (cpuCores < 1) {
            throw new IllegalArgumentException("cpuCores must be at least 1");
        }
        if (memoryBytes < 1) {
            throw new IllegalArgumentException("memoryBytes must be at least 1");
        }
    }
}
