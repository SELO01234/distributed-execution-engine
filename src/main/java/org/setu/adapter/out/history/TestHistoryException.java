package org.setu.adapter.out.history;

/**
 * Thrown when {@code PostgresTestHistoryAdapter} cannot fulfil a
 * {@code TestHistoryPort} operation — a connection failure, a SQL error, or
 * any other failure the adapter cannot recover from (e.g. the configured
 * password environment variable is not set). Mirrors
 * {@code adapter.out.config.WorkerCatalogException}'s shape: a plain
 * unchecked exception with a {@code message}-only constructor for
 * validation-style failures with no real underlying exception, and a
 * {@code message}/{@code cause} constructor for the sites that wrap a real
 * {@link java.sql.SQLException}.
 */
public final class TestHistoryException extends RuntimeException {

    public TestHistoryException(String message) {
        super(message);
    }

    public TestHistoryException(String message, Throwable cause) {
        super(message, cause);
    }
}
