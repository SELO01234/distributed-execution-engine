package org.setu.adapter.out.history;

import org.setu.adapter.out.config.HistoryDatabaseConfig;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;
import org.setu.core.ports.out.TestHistoryPort;

import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link TestHistoryPort} implementation backed by a central, shared
 * PostgreSQL database, using plain JDBC ({@code java.sql}) — no ORM, no
 * connection pool.
 *
 * <p><strong>Why plain JDBC with a fresh connection per call, not a pooled
 * data source:</strong> build-runner is a short-lived CLI process (one
 * process per invocation, no server loop — see {@code Main}), and each
 * invocation calls this adapter at most twice (once to read averages before
 * scheduling, once to record results after execution). A connection pool
 * exists to amortize connection setup cost across many calls within a
 * long-lived process; that cost never materializes here, so a pool would
 * only add lifecycle complexity (a pool to size, warm, and shut down
 * cleanly) with no corresponding benefit. Each port method therefore opens
 * and closes its own {@link Connection} in a try-with-resources block — even
 * {@link #recordResults}, whose three-step transaction all happens within
 * that one connection, opened once and committed/closed at the end.
 *
 * <p><strong>Why idempotent {@code CREATE TABLE IF NOT EXISTS} DDL, not a
 * migration framework:</strong> the adapter owns two small tables with a
 * stable, simple shape. A migration framework (Flyway, Liquibase, etc.)
 * earns its keep when a schema evolves through many versions across many
 * deployments that need to be tracked and sequenced; for tables with no
 * planned schema history, idempotent DDL run on every startup is simpler,
 * has no extra dependency, and is trivially safe to re-run concurrently from
 * many independent {@code build-runner} invocations (Postgres's
 * {@code IF NOT EXISTS} is safe under concurrent creation attempts).
 *
 * <p><strong>Rolling window, not an unbounded log or a single last value:
 * </strong> history is kept as the newest {@link #ROLLING_WINDOW_SIZE} runs
 * per {@code (project, class)}, pruned back down to that size on every
 * write. Storing only the single most recent duration would let one noisy
 * sample (e.g. a cold-start JVM/Spring context on a class's very first
 * recorded run) permanently drive every future scheduling decision — this
 * is exactly the regression that motivated this revision. Storing every run
 * forever, on the other hand, is unbounded growth in service of drill-down
 * or trend-chart use cases nothing in this codebase currently reads. A
 * bounded rolling window averages over several samples (smoothing out one
 * noisy outlier) while still adapting to genuine duration changes — e.g. a
 * class getting refactored — within about {@link #ROLLING_WINDOW_SIZE} runs,
 * rather than being dragged down by years-old data the way an all-time
 * average would be.
 *
 * <p><strong>{@code project} as a real table:</strong> gives
 * {@code test_class_execution} rows a proper {@code ON DELETE CASCADE}
 * anchor (deleting a project's row cleans up all of its execution history in
 * one step) and a clean home for any future project-level metadata, even
 * though nothing about the current data is denormalized without it.
 *
 * <p><strong>Fail-fast on construction:</strong> the constructor itself
 * opens a connection and runs the schema-init DDL immediately, throwing
 * {@link TestHistoryException} if either step fails. This is deliberate: an
 * unreachable or misconfigured history database must stop the whole
 * {@code build-runner} invocation with a clear configuration error *before*
 * any tests run — exactly the same fail-fast contract
 * {@code adapter.out.config.WorkerCatalogException} already gives a bad
 * worker catalog — rather than silently degrading scheduling quality by
 * falling back to even distribution mid-run. Callers that want the
 * "DB not configured, use even distribution" fallback are expected to make
 * that decision *before* constructing this adapter (see
 * {@code core.service.history.NoOpTestHistoryPort} and {@code Main}'s
 * composition root), not by catching a construction failure here.
 *
 * <p>Every value bound into a query is a JDBC bind parameter
 * ({@link PreparedStatement}) — nothing is ever string-concatenated into
 * SQL, including {@code projectKey}, every test unit id, and the rolling
 * window size, all of which are either caller-controlled strings that could
 * otherwise carry SQL metacharacters, or values that belong in bind slots on
 * principle regardless of origin.
 */
public final class PostgresTestHistoryAdapter implements TestHistoryPort {

    /**
     * How many of the newest runs to keep per {@code (project, class)}.
     * Chosen as a fixed default — large enough that a single noisy sample
     * (e.g. one cold-start run) cannot dominate the average, small enough
     * that per-class storage stays trivial and the average still adapts to
     * a genuine duration change (e.g. a refactor) within roughly this many
     * runs rather than being diluted by an ever-growing history. Not
     * currently exposed via the worker catalog's {@code history} YAML block;
     * easy to promote to a config field later if a fixed default of 10 turns
     * out to be wrong for some project.
     */
    private static final int ROLLING_WINDOW_SIZE = 10;

    private static final String CREATE_PROJECT_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS project (
                id          BIGSERIAL PRIMARY KEY,
                project_key VARCHAR(512) NOT NULL UNIQUE
            )""";

    private static final String CREATE_TEST_CLASS_EXECUTION_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS test_class_execution (
                id               BIGSERIAL PRIMARY KEY,
                project_id       BIGINT REFERENCES project(id) ON DELETE CASCADE NOT NULL,
                class_name       VARCHAR(1024) NOT NULL,
                duration_millis  BIGINT        NOT NULL,
                outcome          VARCHAR(16)   NOT NULL,
                executed_at      TIMESTAMPTZ   NOT NULL
            )""";

    private static final String CREATE_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_test_class_execution_lookup
                ON test_class_execution (project_id, class_name, executed_at DESC)""";

    // Upsert-returning-id: resolves the project row to its surrogate key in
    // a single round trip, creating it on first sight. The DO UPDATE SET
    // (a no-op re-write of the same value) is what makes RETURNING id valid
    // on the conflict path too — a plain DO NOTHING returns no row when the
    // key already exists.
    private static final String UPSERT_PROJECT_SQL = """
            INSERT INTO project (project_key) VALUES (?)
            ON CONFLICT (project_key) DO UPDATE SET project_key = EXCLUDED.project_key
            RETURNING id""";

    private static final String SELECT_PROJECT_ID_SQL = """
            SELECT id FROM project WHERE project_key = ?""";

    private static final String INSERT_EXECUTION_SQL = """
            INSERT INTO test_class_execution
                (project_id, class_name, duration_millis, outcome, executed_at)
            VALUES (?, ?, ?, ?, ?)""";

    // Keeps only the newest ROLLING_WINDOW_SIZE rows per class within this
    // project; everything older is deleted. Run once per recordResults call,
    // after the new batch has been inserted, so a class's window always
    // reflects its most recent ROLLING_WINDOW_SIZE runs including this one.
    private static final String PRUNE_ROLLING_WINDOW_SQL = """
            DELETE FROM test_class_execution
            WHERE id IN (
                SELECT id FROM (
                    SELECT id, ROW_NUMBER() OVER (
                        PARTITION BY class_name ORDER BY executed_at DESC
                    ) AS rn
                    FROM test_class_execution
                    WHERE project_id = ?
                ) ranked
                WHERE rn > ?
            )""";

    // outcome <> 'SKIPPED': a skipped test tells us nothing about how long
    // the test actually runs, so it must never dilute the average. Rows
    // older than the rolling window are already gone by write time, so this
    // naturally averages over at most ROLLING_WINDOW_SIZE runs per class.
    private static final String SELECT_AVERAGE_DURATIONS_SQL = """
            SELECT class_name, AVG(duration_millis) AS avg_duration_millis
            FROM test_class_execution
            WHERE project_id = ? AND class_name = ANY (?) AND outcome <> 'SKIPPED'
            GROUP BY class_name""";

    private static final String VARCHAR_ARRAY_TYPE = "varchar";

    private final HistoryDatabaseConfig config;
    private final String jdbcUrl;

    /**
     * @param config the central history database's connection details;
     *               must not be {@code null}
     * @throws TestHistoryException if the database cannot be reached, the
     *                                configured password environment
     *                                variable is not set, or the idempotent
     *                                schema-init DDL fails
     */
    public PostgresTestHistoryAdapter(HistoryDatabaseConfig config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.jdbcUrl = "jdbc:postgresql://" + config.host() + ":" + config.port() + "/" + config.database();
        verifyConnectivityAndInitializeSchema();
    }

    private void verifyConnectivityAndInitializeSchema() {
        try (Connection connection = openConnection();
             Statement statement = connection.createStatement()) {
            // project must exist before test_class_execution, since the
            // latter's FK references it.
            statement.executeUpdate(CREATE_PROJECT_TABLE_SQL);
            statement.executeUpdate(CREATE_TEST_CLASS_EXECUTION_TABLE_SQL);
            statement.executeUpdate(CREATE_INDEX_SQL);
        } catch (SQLException e) {
            throw new TestHistoryException(
                    "failed to connect to or initialize the history database at '" + jdbcUrl + "': " + e.getMessage(), e);
        }
    }

    /**
     * Opens a new, short-lived connection. The password is resolved fresh
     * from the environment on every call (never cached in a field): this is
     * a short-lived CLI process whose environment does not change mid-run,
     * so caching would offer no real benefit, and reading fresh keeps the
     * adapter from ever holding a credential in memory for longer than a
     * single connection attempt needs it.
     */
    private Connection openConnection() {
        String password = System.getenv(config.passwordEnv());
        if (password == null) {
            throw new TestHistoryException(
                    "history database password environment variable '" + config.passwordEnv()
                            + "' is not set; configure it or point 'password_env' in the worker catalog's "
                            + "'history' block at a different environment variable");
        }
        try {
            return DriverManager.getConnection(jdbcUrl, config.username(), password);
        } catch (SQLException e) {
            // Deliberately omit the password from this message; jdbcUrl and
            // the username are safe to log, the password never is.
            throw new TestHistoryException(
                    "failed to open a connection to the history database at '" + jdbcUrl
                            + "' as user '" + config.username() + "': " + e.getMessage(), e);
        }
    }

    /**
     * Looks up average durations for {@code testUnitIds} within
     * {@code projectKey}'s rolling window.
     *
     * <p>Short-circuits on the project lookup: if {@code projectKey} has no
     * row in {@code project}, this project has no history at all yet, and
     * there is nothing to gain by also querying {@code test_class_execution}
     * (it can only be empty too, for a project with no {@code id} to match
     * against). Returning {@code Map.of()} immediately preserves this port's
     * "no fabricated default" contract for a cold-start project the same way
     * it does for individual unknown ids.
     */
    @Override
    public Map<TestUnitId, Duration> averageDurations(String projectKey, List<TestUnitId> testUnitIds) {
        Objects.requireNonNull(projectKey, "projectKey must not be null");
        Objects.requireNonNull(testUnitIds, "testUnitIds must not be null");
        if (testUnitIds.isEmpty()) {
            return Map.of();
        }

        String[] ids = testUnitIds.stream().map(TestUnitId::value).toArray(String[]::new);

        try (Connection connection = openConnection()) {
            Long projectId = selectProjectId(connection, projectKey);
            if (projectId == null) {
                return Map.of();
            }

            Array idsArray = connection.createArrayOf(VARCHAR_ARRAY_TYPE, ids);
            try (PreparedStatement statement = connection.prepareStatement(SELECT_AVERAGE_DURATIONS_SQL)) {
                statement.setLong(1, projectId);
                statement.setArray(2, idsArray);
                Map<TestUnitId, Duration> averages = new HashMap<>();
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        TestUnitId id = new TestUnitId(resultSet.getString("class_name"));
                        long avgMillis = Math.round(resultSet.getDouble("avg_duration_millis"));
                        averages.put(id, Duration.ofMillis(avgMillis));
                    }
                }
                return averages;
            }
        } catch (SQLException e) {
            throw new TestHistoryException(
                    "failed to read average test durations for project '" + projectKey
                            + "' from the history database: " + e.getMessage(), e);
        }
    }

    private Long selectProjectId(Connection connection, String projectKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_PROJECT_ID_SQL)) {
            statement.setString(1, projectKey);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                return resultSet.getLong("id");
            }
        }
    }

    /**
     * Records {@code testResults} and prunes each affected class back down
     * to its rolling window, all within a single JDBC transaction: resolving
     * (or creating) the project row, batch-inserting the new executions, and
     * pruning old ones back to {@link #ROLLING_WINDOW_SIZE} per class must
     * either all succeed or all be rolled back together. Without a shared
     * transaction, a failure between steps could leave the batch inserted
     * but the window over-sized (stale rows never pruned), or — worse — the
     * window pruned against a project id whose new batch never actually
     * landed. {@link Connection#setAutoCommit(boolean)} is disabled for the
     * duration of the call and the connection is closed (via
     * try-with-resources) only after an explicit commit or rollback.
     */
    @Override
    public void recordResults(String projectKey, List<TestResult> testResults) {
        Objects.requireNonNull(projectKey, "projectKey must not be null");
        Objects.requireNonNull(testResults, "testResults must not be null");
        if (testResults.isEmpty()) {
            return;
        }

        // One timestamp for the whole batch: TestResult carries no per-test
        // timestamp of its own, and every result in this call belongs to the
        // same execution run, so a single "recorded at" instant is accurate
        // and avoids a spurious call to Instant.now() per row.
        Timestamp executedAt = Timestamp.from(Instant.now());

        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try {
                long projectId = upsertProjectId(connection, projectKey);
                insertExecutions(connection, projectId, testResults, executedAt);
                pruneRollingWindow(connection, projectId);
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new TestHistoryException(
                    "failed to record " + testResults.size() + " test result(s) for project '" + projectKey
                            + "' in the history database: " + e.getMessage(), e);
        }
    }

    private long upsertProjectId(Connection connection, String projectKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(UPSERT_PROJECT_SQL)) {
            statement.setString(1, projectKey);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next(); // guaranteed exactly one row: RETURNING id on an upsert that always matches or inserts
                return resultSet.getLong("id");
            }
        }
    }

    private void insertExecutions(
            Connection connection, long projectId, List<TestResult> testResults, Timestamp executedAt)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_EXECUTION_SQL)) {
            for (TestResult testResult : testResults) {
                statement.setLong(1, projectId);
                statement.setString(2, testResult.testUnitId().value());
                statement.setLong(3, testResult.duration().toMillis());
                statement.setString(4, testResult.outcome().name());
                statement.setTimestamp(5, executedAt);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private void pruneRollingWindow(Connection connection, long projectId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(PRUNE_ROLLING_WINDOW_SQL)) {
            statement.setLong(1, projectId);
            statement.setInt(2, ROLLING_WINDOW_SIZE);
            statement.executeUpdate();
        }
    }
}
