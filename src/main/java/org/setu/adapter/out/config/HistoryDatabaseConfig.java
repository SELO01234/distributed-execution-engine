package org.setu.adapter.out.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Connection details for the central, shared PostgreSQL store that backs
 * {@code TestHistoryPort} (see {@code adapter.out.history.PostgresTestHistoryAdapter}),
 * parsed from an optional {@code history:} block alongside {@code runners:}
 * in the same worker catalog YAML file (see {@link WorkerCatalog#history()}).
 *
 * <p>If the YAML file declares no {@code history:} block at all,
 * {@link WorkerCatalog#history()} is simply {@code null} and the composition
 * root falls back to even distribution with no DB involved — see
 * {@code core.service.history.NoOpTestHistoryPort}. This record only exists
 * to describe how to *reach* the database, never how to authenticate to it:
 * {@code passwordEnv} names an environment variable to read the password
 * from at connection time; the actual password is never a field on this
 * record, and never a value that can appear in the YAML file itself. This is
 * deliberate — a worker catalog is an externally-supplied document that may
 * be shared, checked into a repository, or handed between teams, and a
 * database credential must never sit in a file like that.
 *
 * <p>Annotated explicitly (rather than relying on javac's {@code -parameters}
 * flag, which this project's compiler configuration does not enable) so
 * record binding works regardless of compiler settings, mirroring
 * {@link RunnerCatalogEntry}/{@link RuntimeCatalogEntry}.
 *
 * @param host        the database host, e.g. {@code "db.internal.example.com"};
 *                     required
 * @param port         the database port; optional, defaults to {@code 5432}
 *                     (Postgres' standard port) when the YAML omits it
 * @param database    the database name to connect to; required
 * @param username    the database username to authenticate as; required
 * @param passwordEnv the *name* of an environment variable to read the
 *                     database password from at connection time — never the
 *                     password itself; optional, defaults to
 *                     {@code "BUILD_RUNNER_DB_PASSWORD"} when the YAML omits
 *                     it
 */
public record HistoryDatabaseConfig(
        @JsonProperty("host") String host,
        @JsonProperty("port") Integer port,
        @JsonProperty("database") String database,
        @JsonProperty("username") String username,
        @JsonProperty("password_env") String passwordEnv) {

    /**
     * The Postgres standard port, used when the YAML's {@code history} block
     * omits {@code port}.
     */
    public static final int DEFAULT_PORT = 5432;

    /**
     * The environment variable name used when the YAML's {@code history}
     * block omits {@code password_env}.
     */
    public static final String DEFAULT_PASSWORD_ENV = "BUILD_RUNNER_DB_PASSWORD";

    @JsonCreator
    public HistoryDatabaseConfig {
        // port/passwordEnv are independently optional on the YAML shape (see
        // RuntimeCatalogEntry's cpuCores/memory for the same "fill missing
        // optional fields at construction time" precedent), but unlike that
        // record's cpuCores (left null and resolved later by the caller,
        // since its default depends on caller context), a default DB port
        // and env var name are always the same constant regardless of who
        // reads this record — so it's simpler and less error-prone to fill
        // them in once here than to make every caller repeat the same
        // null-check.
        port = port != null ? port : DEFAULT_PORT;
        passwordEnv = passwordEnv != null && !passwordEnv.isBlank() ? passwordEnv : DEFAULT_PASSWORD_ENV;
    }
}
