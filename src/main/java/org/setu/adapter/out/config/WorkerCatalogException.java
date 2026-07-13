package org.setu.adapter.out.config;

/**
 * Thrown when a worker catalog YAML file cannot be read/parsed, or when the
 * entry {@link WorkerCatalogLoader#resolveDefault} or {@link
 * WorkerCatalogLoader#resolveForJavaVersion} would select for a given runner
 * type is malformed or ambiguous (missing image, multiple/no default
 * runtime, multiple runtimes declaring the same detected version, an
 * unparseable resource quantity, etc).
 */
public final class WorkerCatalogException extends RuntimeException {

    public WorkerCatalogException(String message) {
        super(message);
    }

    public WorkerCatalogException(String message, Throwable cause) {
        super(message, cause);
    }
}
