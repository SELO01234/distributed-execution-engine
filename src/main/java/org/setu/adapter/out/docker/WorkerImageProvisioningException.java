package org.setu.adapter.out.docker;

/**
 * Thrown by {@link DockerWorkerImageProvisioner} when a runner's worker
 * image cannot be made available: either no Docker build context is bundled
 * for that runner, or the Docker daemon rejected the build.
 */
public final class WorkerImageProvisioningException extends RuntimeException {

    public WorkerImageProvisioningException(String message, Throwable cause) {
        super(message, cause);
    }
}
