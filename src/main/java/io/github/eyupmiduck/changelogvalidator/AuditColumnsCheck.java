package io.github.eyupmiduck.changelogvalidator;

import java.sql.*;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Checks the project-wide audit-column convention on a set of schemas: every
 * base table must have {@code created_at} and {@code updated_at}, both
 * {@code timestamptz NOT NULL DEFAULT now()}, and must carry an enabled
 * {@code BEFORE UPDATE ... FOR EACH ROW} trigger so {@code updated_at} is
 * refreshed on every {@code UPDATE} regardless of the caller.
 *
 * <p>The catalog check ({@link #findViolations}) is structural: it verifies the
 * columns and that a suitable unrestricted ({@code BEFORE UPDATE ... FOR EACH
 * ROW}, with no {@code UPDATE OF} column list and no {@code WHEN} clause)
 * trigger exists, optionally from a configured set of trigger functions. The
 * behavioral probe
 * ({@link #probeUpdate}) goes further and verifies on a real row that an
 * {@code UPDATE} refreshes {@code updated_at} and preserves {@code created_at},
 * rolling the change back afterwards.
 */
public final class AuditColumnsCheck {

    private static final String TIMESTAMPTZ = "timestamp with time zone";

    /**
     * A default expression that evaluates to the transaction timestamp, after
     * allowing for a precision specifier, balanced surrounding parentheses and an
     * explicit cast to a timestamp type, all of which {@code pg_get_expr} may
     * render. An unrelated cast (for example {@code now()::date}) is rejected.
     */
    private static final String NOW_FUNCTION =
            "(?:now\\(\\)|current_timestamp(?:\\(\\d*\\))?|transaction_timestamp\\(\\))";

    private static final Pattern NOW_DEFAULT = Pattern.compile(
            "(?:\\(" + NOW_FUNCTION + "\\)|" + NOW_FUNCTION + ")"
                    + "(?:::(?:timestamptz|timestamp(?:\\(\\d*\\))?(?:\\s+(?:with|without)\\s+time\\s+zone)?))?",
            Pattern.CASE_INSENSITIVE);

    /**
     * The value the probe writes to {@code updated_at}; a working trigger
     * overwrites it with the transaction timestamp.
     */
    private static final OffsetDateTime SENTINEL = OffsetDateTime.parse("2000-01-01T00:00:00Z");

    /**
     * How far {@code updated_at} may be from the transaction timestamp, allowing
     * for a column's declared precision and driver truncation. A fixed or copied
     * value outside this window means the trigger did not refresh it.
     */
    private static final Duration MAX_REFRESH_DRIFT = Duration.ofSeconds(1);

    /**
     * The SQL placeholders, in textual order, are: (1) the expected trigger
     * functions array, (2) the same expected array for the membership predicate,
     * and (3) the schema names array. Keep the bindings in step with the query.
     */
    private static final String VIOLATION_QUERY = """
            SELECT n.nspname AS schema_name,
                   c.relname AS table_name,
                   max(CASE WHEN a.attname = 'created_at'
                       THEN format_type(a.atttypid, NULL) END) AS created_type,
                   max(CASE WHEN a.attname = 'created_at'
                       THEN a.attnotnull::text END) AS created_not_null,
                   max(CASE WHEN a.attname = 'created_at'
                       THEN pg_get_expr(d.adbin, d.adrelid) END) AS created_default,
                   max(CASE WHEN a.attname = 'updated_at'
                       THEN format_type(a.atttypid, NULL) END) AS updated_type,
                   max(CASE WHEN a.attname = 'updated_at'
                       THEN a.attnotnull::text END) AS updated_not_null,
                   max(CASE WHEN a.attname = 'updated_at'
                       THEN pg_get_expr(d.adbin, d.adrelid) END) AS updated_default,
                   (SELECT count(*)
                    FROM pg_catalog.pg_trigger t
                    JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
                    JOIN pg_catalog.pg_namespace pn ON pn.oid = p.pronamespace
                    WHERE t.tgrelid = c.oid
                        AND NOT t.tgisinternal
                        AND t.tgenabled IN ('O', 'A')
                        AND (t.tgtype & 1) <> 0
                        AND (t.tgtype & 2) <> 0
                        AND (t.tgtype & 16) <> 0
                        AND t.tgattr = ''::int2vector
                        AND t.tgqual IS NULL
                        AND (cardinality(?::text[]) = 0
                             OR pn.nspname || '.' || p.proname = ANY (?::text[]))) AS update_triggers
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            LEFT JOIN pg_catalog.pg_attribute a
                ON a.attrelid = c.oid
                    AND a.attname IN ('created_at', 'updated_at')
                    AND a.attnum > 0
                    AND NOT a.attisdropped
            LEFT JOIN pg_catalog.pg_attrdef d
                ON d.adrelid = c.oid AND d.adnum = a.attnum
            WHERE n.nspname = ANY (?)
                AND c.relkind IN ('r', 'p')
                AND NOT c.relispartition
            GROUP BY n.nspname, c.relname, c.oid
            ORDER BY 1, 2
            """;

    private AuditColumnsCheck() {
    }

    /**
     * Finds every base table in {@code schemas} that does not follow the
     * audit-column convention, accepting any suitable trigger function. Use
     * {@link #findViolations(Connection, Collection, Collection)} when the
     * project has a known trigger function: an unrelated {@code BEFORE UPDATE}
     * trigger must not satisfy the convention.
     *
     * @param connection an open connection to the database to check
     * @param schemas    the schemas whose tables are checked
     * @return the violations, ordered by schema and table
     * @throws SQLException             if the catalog cannot be read
     * @throws IllegalArgumentException if {@code schemas} is empty or names a
     *                                  schema that does not exist
     */
    public static List<Violation> findViolations(Connection connection, Collection<String> schemas) throws SQLException {
        return findViolations(connection, schemas, List.of());
    }

    /**
     * Finds every base table in {@code schemas} that does not follow the
     * audit-column convention: a missing or mistyped {@code created_at} or
     * {@code updated_at}, a column that is nullable or whose default is not
     * {@code now()}, or a table with no enabled unrestricted {@code BEFORE
     * UPDATE ... FOR EACH ROW} trigger.
     *
     * <p>When {@code expectedTriggerFunctions} is non-empty, the trigger must
     * also run one of those functions, named {@code schema.function}. An
     * unrelated trigger function (for example an immutability trigger) then no
     * longer satisfies the convention. An empty collection accepts any suitable
     * trigger, preserving the historical behavior.
     *
     * @param connection               an open connection to the database to check
     * @param schemas                  the schemas whose tables are checked
     * @param expectedTriggerFunctions the allowed trigger functions as
     *                                 {@code schema.function}, or empty to
     *                                 accept any function
     * @return the violations, ordered by schema and table
     * @throws SQLException             if the catalog cannot be read
     * @throws IllegalArgumentException if a schema is missing, or a schema or
     *                                  expected function name is blank or malformed
     */
    public static List<Violation> findViolations(Connection connection, Collection<String> schemas,
                                                 Collection<String> expectedTriggerFunctions)
            throws SQLException {
        Objects.requireNonNull(expectedTriggerFunctions, "expectedTriggerFunctions");
        if (schemas.isEmpty()) {
            throw new IllegalArgumentException("at least one schema is required");
        }
        for (String function : expectedTriggerFunctions) {
            validateExpectedTriggerFunction(function);
        }
        String[] names = schemas.toArray(String[]::new);
        String[] expected = expectedTriggerFunctions.toArray(String[]::new);
        List<Violation> violations = new ArrayList<>();
        Array schemaArray = connection.createArrayOf("text", names);
        Array expectedArray = null;
        Throwable failure = null;
        try {
            expectedArray = connection.createArrayOf("text", expected);
            assertSchemasExist(connection, schemaArray, schemas);
            try (PreparedStatement statement = connection.prepareStatement(VIOLATION_QUERY)) {
                // The expected-function placeholders are in the SELECT subquery,
                // so they precede the outer schema placeholder in the text.
                statement.setArray(1, expectedArray);
                statement.setArray(2, expectedArray);
                statement.setArray(3, schemaArray);
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        String schema = resultSet.getString("schema_name");
                        String table = resultSet.getString("table_name");
                        checkColumn(violations, schema, table, "created_at",
                                resultSet.getString("created_type"),
                                resultSet.getString("created_not_null"),
                                resultSet.getString("created_default"));
                        checkColumn(violations, schema, table, "updated_at",
                                resultSet.getString("updated_type"),
                                resultSet.getString("updated_not_null"),
                                resultSet.getString("updated_default"));
                        if (resultSet.getInt("update_triggers") == 0) {
                            String problem = expected.length == 0
                                    ? "no enabled BEFORE UPDATE FOR EACH ROW trigger"
                                    : "no enabled BEFORE UPDATE FOR EACH ROW trigger using "
                                    + String.join(", ", expectedTriggerFunctions);
                            violations.add(new Violation(schema, table, problem));
                        }
                    }
                }
            }
        } catch (SQLException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            SQLException cleanupFailure = null;
            if (expectedArray != null) {
                try {
                    expectedArray.free();
                } catch (SQLException cleanup) {
                    if (failure != null) {
                        failure.addSuppressed(cleanup);
                    } else {
                        cleanupFailure = cleanup;
                    }
                }
            }
            try {
                schemaArray.free();
            } catch (SQLException cleanup) {
                if (failure != null) {
                    failure.addSuppressed(cleanup);
                } else if (cleanupFailure != null) {
                    cleanupFailure.addSuppressed(cleanup);
                } else {
                    cleanupFailure = cleanup;
                }
            }
            if (failure == null && cleanupFailure != null) {
                throw cleanupFailure;
            }
        }
        return violations;
    }

    /**
     * Rejects a malformed expected trigger function before querying: the
     * configuration is a schema.function pair matched against the catalog's
     * schema-qualified proc name.
     */
    private static void validateExpectedTriggerFunction(String function) {
        if (function == null || function.isBlank()) {
            throw new IllegalArgumentException("expected trigger function names must not be blank");
        }
        int dot = function.indexOf('.');
        boolean malformed = dot <= 0 || dot != function.lastIndexOf('.')
                || dot == function.length() - 1
                || function.codePoints().anyMatch(Character::isWhitespace)
                || function.indexOf('"') >= 0;
        if (malformed) {
            throw new IllegalArgumentException(
                    "expected trigger function must be schema.function without whitespace or quotes: "
                            + function);
        }
    }

    /**
     * Fails when a requested schema does not exist, so a typo cannot turn the
     * catalog check into a vacuous pass.
     */
    private static void assertSchemasExist(Connection connection, Array schemaArray, Collection<String> schemas)
            throws SQLException {
        Set<String> missing = new LinkedHashSet<>(schemas);
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT nspname FROM pg_catalog.pg_namespace WHERE nspname = ANY (?)")) {
            statement.setArray(1, schemaArray);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    missing.remove(resultSet.getString(1));
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("schema not found: " + missing);
        }
    }

    /**
     * Returns whether the relation is a partitioned table. The probe's {@code
     * ctid} lookup is only safe on an ordinary physical relation.
     */
    private static boolean isPartitioned(Connection connection, String schema, String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                        SELECT EXISTS (
                            SELECT 1
                            FROM pg_catalog.pg_class AS c
                            JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                            WHERE n.nspname = ? AND c.relname = ? AND c.relkind = 'p'
                        )
                        """)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getBoolean(1);
            }
        }
    }

    /**
     * Probes a table's audit columns on a real row: it updates one row's
     * {@code updated_at} to a sentinel in the past and reads the result back,
     * so a working trigger overwrites the sentinel with the transaction
     * timestamp and leaves {@code created_at} alone. The update is rolled back,
     * so the table is left unchanged.
     *
     * <p>The probe manages the connection's transaction state: when the
     * connection is in autocommit mode it starts a transaction and rolls it
     * back, and otherwise it uses a savepoint, so a caller's in-flight
     * transaction is never committed or discarded. Autocommit is restored only
     * after a successful rollback; on rollback failure the connection is left
     * in manual-commit mode rather than committing the probe's update.
     *
     * <p>To reduce a false pass, the probe prefers the row whose existing
     * {@code created_at} and {@code updated_at} are oldest, so a broken trigger
     * that copies either value produces a timestamp far from the transaction
     * timestamp. A table whose every row was created in the current transaction
     * has no such row: a trigger that copies {@code created_at} then writes the
     * transaction timestamp itself and is indistinguishable from a genuine
     * refresh. That residual blind spot is inherent to probing inside a live
     * transaction.
     *
     * @param connection an open connection to the database
     * @param schema     the table's schema
     * @param table      the table to probe
     * @return the probe result, or empty when the table has no rows to probe or
     * is partitioned (where {@code ctid} is not a safe row identity)
     * @throws SQLException if the probe cannot run
     */
    public static Optional<Probe> probeUpdate(Connection connection, String schema, String table)
            throws SQLException {
        if (isPartitioned(connection, schema, table)) {
            return Optional.empty();
        }
        String qualified = quoteIdentifier(schema) + "." + quoteIdentifier(table);
        boolean autoCommit = connection.getAutoCommit();
        Savepoint savepoint = null;
        if (autoCommit) {
            connection.setAutoCommit(false);
        } else {
            savepoint = connection.setSavepoint();
        }
        SQLException failure = null;
        try {
            String ctid;
            OffsetDateTime createdAt;
            try (PreparedStatement select = connection.prepareStatement(
                    // Prefer the row whose audit values are oldest, so a broken
                    // trigger that copies created_at or the old updated_at
                    // yields a value far from the transaction timestamp instead
                    // of one that happens to equal it.
                    "SELECT ctid::text AS ctid, created_at FROM " + qualified
                            + " ORDER BY greatest(created_at, updated_at) ASC LIMIT 1 FOR UPDATE")) {
                try (ResultSet resultSet = select.executeQuery()) {
                    if (!resultSet.next()) {
                        return Optional.empty();
                    }
                    ctid = resultSet.getString("ctid");
                    createdAt = resultSet.getObject("created_at", OffsetDateTime.class);
                }
            }

            OffsetDateTime afterCreatedAt;
            OffsetDateTime afterUpdatedAt;
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE " + qualified + " SET updated_at = ? WHERE ctid = ?::tid"
                            + " RETURNING created_at, updated_at")) {
                update.setObject(1, SENTINEL);
                update.setString(2, ctid);
                try (ResultSet resultSet = update.executeQuery()) {
                    if (!resultSet.next()) {
                        // The initial SELECT found a row, but a BEFORE UPDATE
                        // trigger returned NULL and suppressed the update.
                        return Optional.of(new Probe(schema, table, false, false));
                    }
                    afterCreatedAt = resultSet.getObject("created_at", OffsetDateTime.class);
                    afterUpdatedAt = resultSet.getObject("updated_at", OffsetDateTime.class);
                }
            }

            OffsetDateTime transactionTimestamp = transactionTimestamp(connection);
            boolean refreshed = afterUpdatedAt != null
                    && afterUpdatedAt.isAfter(SENTINEL)
                    && transactionTimestamp != null
                    && Duration.between(transactionTimestamp, afterUpdatedAt).abs()
                    .compareTo(MAX_REFRESH_DRIFT) <= 0;
            boolean createdPreserved = Objects.equals(createdAt, afterCreatedAt);
            return Optional.of(new Probe(schema, table, refreshed, createdPreserved));
        } catch (SQLException e) {
            failure = e;
            throw e;
        } finally {
            try {
                if (autoCommit) {
                    connection.rollback();
                    // Changing to autocommit commits the current transaction, so do
                    // it only after the rollback has succeeded.
                    connection.setAutoCommit(true);
                } else if (savepoint != null) {
                    SQLException rollbackFailure = null;
                    try {
                        connection.rollback(savepoint);
                    } catch (SQLException rollback) {
                        rollbackFailure = rollback;
                    } finally {
                        try {
                            // ROLLBACK TO SAVEPOINT leaves the savepoint defined;
                            // release it so a long-lived caller transaction does
                            // not accumulate savepoints, even when the rollback
                            // itself failed.
                            connection.releaseSavepoint(savepoint);
                        } catch (SQLException release) {
                            if (rollbackFailure != null) {
                                release.addSuppressed(rollbackFailure);
                            }
                            throw release;
                        }
                        if (rollbackFailure != null) {
                            throw rollbackFailure;
                        }
                    }
                }
            } catch (SQLException cleanup) {
                if (failure == null) {
                    throw cleanup;
                }
                // The probe failure is the useful one; keep the cleanup failure as
                // context instead of letting it replace the primary exception.
                failure.addSuppressed(cleanup);
            }
        }
    }

    /**
     * Reads PostgreSQL's transaction timestamp, the value {@code now()} returns
     * inside the probe's transaction.
     */
    private static OffsetDateTime transactionTimestamp(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT now()");
             ResultSet resultSet = statement.executeQuery()) {
            resultSet.next();
            return resultSet.getObject(1, OffsetDateTime.class);
        }
    }

    private static void checkColumn(List<Violation> violations, String schema, String table, String column,
                                    String type, String notNull, String defaultValue) {
        if (type == null) {
            violations.add(new Violation(schema, table, column + " is missing"));
            return;
        }
        if (!TIMESTAMPTZ.equals(type)) {
            violations.add(new Violation(schema, table, column + " must be " + TIMESTAMPTZ + ", was " + type));
        }
        if (!"true".equals(notNull)) {
            violations.add(new Violation(schema, table, column + " must be NOT NULL"));
        }
        if (defaultValue == null || !NOW_DEFAULT.matcher(defaultValue).matches()) {
            violations.add(new Violation(schema, table, column + " must default to now(), was " + defaultValue));
        }
    }

    private static String quoteIdentifier(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    /**
     * One way a table departs from the audit-column convention.
     *
     * @param schema  the table's schema
     * @param table   the table name
     * @param problem a human-readable description of the violation
     */
    public record Violation(String schema, String table, String problem) {

        /**
         * Formats the violation for an assertion message.
         *
         * @return a human-readable description
         */
        public String describe() {
            return schema + "." + table + ": " + problem;
        }
    }

    /**
     * The result of {@link #probeUpdate}: whether an {@code UPDATE} refreshed
     * {@code updated_at} and preserved {@code created_at}.
     *
     * <p>When a {@code BEFORE UPDATE} trigger suppresses the update, the
     * post-update row is never observed, so both flags are reported as
     * {@code false} even though {@code created_at} was in fact left unchanged.
     *
     * @param schema             the probed table's schema
     * @param table              the probed table name
     * @param updatedAtRefreshed whether the trigger overwrote the sentinel
     * @param createdAtPreserved whether {@code created_at} was left unchanged, or
     *                           {@code false} when a suppressed update meant the
     *                           post-update row was never observed
     */
    public record Probe(String schema, String table, boolean updatedAtRefreshed, boolean createdAtPreserved) {

        /**
         * Returns whether both expectations held.
         *
         * @return {@code true} when {@code updated_at} was refreshed and
         * {@code created_at} was preserved
         */
        public boolean passed() {
            return updatedAtRefreshed && createdAtPreserved;
        }

        /**
         * Formats the result for an assertion message.
         *
         * @return a human-readable description
         */
        public String describe() {
            return schema + "." + table + ": updated_at refreshed=" + updatedAtRefreshed
                    + ", created_at preserved=" + createdAtPreserved;
        }
    }
}
