package io.github.eyupmiduck.changelogvalidator;

import io.github.eyupmiduck.changelogvalidator.linter.config.YamlDocuments;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.io.InputStream;
import java.sql.*;
import java.util.*;

/**
 * Runs the {@code plpgsql_check} static analyser over the PL/pgSQL routines in
 * a set of schemas and validates the findings against an allow-list, so a
 * project can fail its build on any unexpected warning.
 *
 * <p>The database must have the {@code plpgsql_check} extension installed.
 * Findings are produced by {@code plpgsql_check_function_tb(...,
 * all_warnings => true, use_incomment_options => false)}, so a routine cannot
 * mute its own findings with an {@code @plpgsql_check_options} comment. A
 * trigger function is analysed once per relation it is attached to (the
 * analyser needs the trigger relation to resolve {@code NEW}/{@code OLD}); an
 * unattached trigger function is reported rather than skipped, and a
 * {@code plpgsql_check_pragma} call inside a routine is reported because it can
 * disable the analyser without an allow-list entry.
 */
public final class PlpgsqlCheck {

    /**
     * The keys an allow-list entry may set. {@code reason} is an annotation that
     * is accepted but ignored; the rest select a finding.
     */
    private static final Set<String> KNOWN_KEYS =
            Set.of("schema", "function", "level", "statement", "message", "reason");

    private PlpgsqlCheck() {
    }

    /**
     * Finds every plpgsql_check warning or error for the functions and
     * procedures in {@code schemas}, with all warning categories enabled.
     *
     * @param connection an open connection to the database to check
     * @param schemas    the schemas whose functions are checked
     * @return the findings, ordered by schema, function and line
     * @throws SQLException             if the check cannot be run
     * @throws IllegalArgumentException if {@code schemas} is empty or names a
     *                                  schema that does not exist
     */
    public static List<Finding> findFindings(Connection connection, Collection<String> schemas) throws SQLException {
        String[] names = schemaNames(schemas);
        List<Finding> findings = new ArrayList<>();
        Array schemaArray = connection.createArrayOf("text", names);
        try {
            assertSchemasExist(connection, schemaArray, names);
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT DISTINCT n.nspname, p.proname, (issue).lineno, (issue).level,
                           (issue).statement, (issue).message
                    FROM pg_catalog.pg_proc AS p
                    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                    JOIN pg_catalog.pg_language AS l ON l.oid = p.prolang
                    CROSS JOIN LATERAL (
                        -- A regular routine is analysed with no trigger relation;
                        -- a trigger function is analysed once per attached
                        -- relation, and skipped when it has none.
                        SELECT tg.tgrelid AS relid
                        FROM pg_catalog.pg_trigger AS tg
                        WHERE tg.tgfoid = p.oid
                          -- Internal rows are FK triggers and the clones propagated to
                          -- each partition; the user-created parent row remains, so
                          -- skipping them avoids re-analysing the body per partition.
                          AND NOT tg.tgisinternal
                        UNION ALL
                        SELECT 0::oid
                        WHERE p.prorettype <> 'pg_catalog.trigger'::pg_catalog.regtype
                    ) AS r
                    -- fatal_errors => false keeps the analysis going after a
                    -- failed statement and reports it as a row, so later
                    -- findings in the same routine are not hidden.
                    CROSS JOIN LATERAL plpgsql_check_function_tb(
                            p.oid::regprocedure, r.relid::regclass,
                            fatal_errors => false, all_warnings => true,
                            use_incomment_options => false
                        ) AS issue
                    WHERE n.nspname = ANY (?)
                        AND p.prokind IN ('f', 'p')
                        AND l.lanname = 'plpgsql'
                        AND NOT EXISTS (
                            SELECT 1
                            FROM pg_catalog.pg_depend AS d
                            WHERE d.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                              AND d.objid = p.oid
                              AND d.deptype = 'e'
                        )
                    ORDER BY 1, 2, 3
                    """)) {
                statement.setArray(1, schemaArray);
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        int line = resultSet.getInt(3);
                        if (resultSet.wasNull()) {
                            // A compilation error has no line; use a sentinel so
                            // the diagnostic does not claim line 0.
                            line = -1;
                        }
                        findings.add(new Finding(
                                resultSet.getString(1),
                                resultSet.getString(2),
                                line,
                                resultSet.getString(4),
                                // statement is NULL for diagnostics that are not
                                // attached to a statement, for example a
                                // compilation error.
                                resultSet.getString(5),
                                resultSet.getString(6)));
                    }
                }
            }
            findings.addAll(unattachedTriggerFindings(connection, schemaArray));
            findings.addAll(pragmaFindings(connection, schemaArray));
            findings.sort(Comparator.comparing(Finding::schema)
                    .thenComparing(Finding::function)
                    .thenComparingInt(Finding::line));
        } finally {
            try {
                schemaArray.free();
            } catch (SQLException ignored) {
                // A cleanup failure must not mask the analyser or validation error.
            }
        }
        return findings;
    }

    /**
     * Reports every PL/pgSQL trigger function with no non-internal trigger.
     * {@code plpgsql_check_function_tb} needs a trigger relation to resolve
     * {@code NEW}/{@code OLD}, so returning nothing would let an unattached
     * (possibly broken) function pass silently.
     */
    private static List<Finding> unattachedTriggerFindings(Connection connection, Array schemaArray)
            throws SQLException {
        List<Finding> findings = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT n.nspname, p.proname
                FROM pg_catalog.pg_proc AS p
                JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                JOIN pg_catalog.pg_language AS l ON l.oid = p.prolang
                WHERE n.nspname = ANY (?)
                  AND p.prokind IN ('f', 'p')
                  AND l.lanname = 'plpgsql'
                  AND p.prorettype = 'pg_catalog.trigger'::pg_catalog.regtype
                  AND NOT EXISTS (
                      SELECT 1
                      FROM pg_catalog.pg_trigger AS tg
                      WHERE tg.tgfoid = p.oid AND NOT tg.tgisinternal
                  )
                  AND NOT EXISTS (
                      SELECT 1
                      FROM pg_catalog.pg_depend AS d
                      WHERE d.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                        AND d.objid = p.oid
                        AND d.deptype = 'e'
                  )
                ORDER BY 1, 2
                """)) {
            statement.setArray(1, schemaArray);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    findings.add(new Finding(resultSet.getString(1), resultSet.getString(2), -1,
                            "error", null,
                            "trigger function is not attached to any trigger; attach it so "
                                    + "plpgsql_check can analyse NEW/OLD"));
                }
            }
        }
        return findings;
    }

    /**
     * Reports a routine that calls {@code plpgsql_check_pragma}. The pragma can
     * disable the analyser from inside the body, which would bypass the
     * allow-list rather than going through a reviewed entry.
     */
    private static List<Finding> pragmaFindings(Connection connection, Array schemaArray) throws SQLException {
        List<Finding> findings = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT n.nspname, p.proname, p.prosrc
                FROM pg_catalog.pg_proc AS p
                JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                JOIN pg_catalog.pg_language AS l ON l.oid = p.prolang
                WHERE n.nspname = ANY (?)
                  AND p.prokind IN ('f', 'p')
                  AND l.lanname = 'plpgsql'
                  AND NOT EXISTS (
                      SELECT 1
                      FROM pg_catalog.pg_depend AS d
                      WHERE d.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                        AND d.objid = p.oid
                        AND d.deptype = 'e'
                  )
                ORDER BY 1, 2
                """)) {
            statement.setArray(1, schemaArray);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    if (!callsPragma(resultSet.getString(3))) {
                        continue;
                    }
                    findings.add(new Finding(resultSet.getString(1), resultSet.getString(2), -1,
                            "error", null,
                            "routine calls plpgsql_check_pragma, which can bypass the allow-list"));
                }
            }
        }
        return findings;
    }

    /**
     * Returns whether a routine body contains an executable call to
     * {@code plpgsql_check_pragma}. Tokenizing ignores comments and string
     * literals, and keyword matching is case-insensitive, so neither a comment
     * mentioning the name nor an differently-cased call can fool the guard.
     */
    private static boolean callsPragma(String body) {
        if (body == null || body.isEmpty()) {
            return false;
        }
        List<Token> tokens = SqlLexer.tokenize(body);
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.isTrivia()) {
                continue;
            }
            boolean named = (token.type() == TokenType.WORD && token.matchesKeyword("plpgsql_check_pragma"))
                    || (token.type() == TokenType.QUOTED_IDENTIFIER
                    && "plpgsql_check_pragma".equals(token.identifier()));
            if (!named) {
                continue;
            }
            for (int next = i + 1; next < tokens.size(); next++) {
                Token candidate = tokens.get(next);
                if (candidate.isTrivia()) {
                    continue;
                }
                if (candidate.type() == TokenType.PUNCTUATION && candidate.text().equals("(")) {
                    return true;
                }
                break;
            }
        }
        return false;
    }

    /**
     * Fails when a requested schema does not exist, so a typo cannot turn the
     * analyser into a vacuous pass.
     */
    private static void assertSchemasExist(Connection connection, Array schemaArray, String[] schemas)
            throws SQLException {
        Set<String> missing = new LinkedHashSet<>(List.of(schemas));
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
     * Counts the PL/pgSQL routines in {@code schemas}, so a contract can fail
     * when a misconfigured schema would otherwise pass vacuously.
     *
     * @param connection an open connection to the database
     * @param schemas    the schemas whose routines are counted
     * @return the number of PL/pgSQL functions and procedures, including
     * unattached trigger functions and excluding extension-owned routines
     * @throws SQLException             if the catalog cannot be read
     * @throws IllegalArgumentException if {@code schemas} is empty or names a
     *                                  schema that does not exist
     */
    public static int countAnalysedRoutines(Connection connection, Collection<String> schemas) throws SQLException {
        String[] names = schemaNames(schemas);
        Array schemaArray = connection.createArrayOf("text", names);
        try {
            assertSchemasExist(connection, schemaArray, names);
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT count(*)::int
                    FROM pg_catalog.pg_proc AS p
                    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                    JOIN pg_catalog.pg_language AS l ON l.oid = p.prolang
                    WHERE n.nspname = ANY (?)
                      AND p.prokind IN ('f', 'p')
                      AND l.lanname = 'plpgsql'
                      AND NOT EXISTS (
                          SELECT 1
                          FROM pg_catalog.pg_depend AS d
                          WHERE d.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                            AND d.objid = p.oid
                            AND d.deptype = 'e'
                      )
                    """)) {
                statement.setArray(1, schemaArray);
                try (ResultSet resultSet = statement.executeQuery()) {
                    resultSet.next();
                    return resultSet.getInt(1);
                }
            }
        } finally {
            try {
                schemaArray.free();
            } catch (SQLException ignored) {
                // A cleanup failure must not mask the count or validation error.
            }
        }
    }

    /**
     * Checks the functions and procedures in {@code schemas} against the
     * allow-list and reports findings no entry accepted and entries that matched
     * nothing.
     *
     * @param connection an open connection to the database to check
     * @param schemas    the schemas whose functions are checked
     * @param allowed    the accepted findings
     * @return the report; empty when every finding was accepted and no entry is
     * stale
     * @throws SQLException if the check cannot be run
     */
    public static Report check(Connection connection, Collection<String> schemas, List<AllowedFinding> allowed)
            throws SQLException {
        Objects.requireNonNull(allowed, "allowed");
        for (AllowedFinding entry : allowed) {
            Objects.requireNonNull(entry, "allowed element");
        }
        List<Finding> findings = findFindings(connection, schemas);

        List<Finding> unexpected = new ArrayList<>();
        boolean[] matched = new boolean[allowed.size()];
        for (Finding finding : findings) {
            boolean accepted = false;
            for (int i = 0; i < allowed.size(); i++) {
                if (allowed.get(i).matches(finding)) {
                    accepted = true;
                    matched[i] = true;
                }
            }
            if (!accepted) {
                unexpected.add(finding);
            }
        }

        List<AllowedFinding> stale = new ArrayList<>();
        for (int i = 0; i < allowed.size(); i++) {
            if (!matched[i]) {
                stale.add(allowed.get(i));
            }
        }
        return new Report(unexpected, stale);
    }

    /**
     * Reads an allow-list from a YAML document: a list of mappings with
     * {@code schema}, {@code function}, {@code level}, {@code statement} and
     * {@code message} keys. The {@code reason} key is accepted as a free-form
     * annotation and ignored. Any other key is rejected, so a misspelled key
     * fails fast instead of silently widening an entry. Each entry must set at
     * least one of the five matching keys, so an entry cannot silently become a
     * catch-all.
     *
     * @param input the YAML document; an empty document yields an empty list
     * @return the accepted findings
     * @throws IOException if the document is malformed, is not a list of
     *                     mappings, contains an unknown key, or an entry sets
     *                     none of the recognised keys
     */
    public static List<AllowedFinding> loadWhitelist(InputStream input) throws IOException {
        Object loaded;
        try {
            loaded = YamlDocuments.safe().load(input);
        } catch (YAMLException e) {
            throw new IOException("plpgsql_check whitelist is not valid YAML", e);
        }
        if (loaded == null) {
            return List.of();
        }
        if (!(loaded instanceof List<?> entries)) {
            throw new IOException("plpgsql_check whitelist must be a YAML list");
        }

        List<AllowedFinding> allowed = new ArrayList<>();
        for (int index = 0; index < entries.size(); index++) {
            Object item = entries.get(index);
            if (!(item instanceof Map<?, ?> entry)) {
                throw new IOException("plpgsql_check whitelist entries must be mappings");
            }
            for (Object key : entry.keySet()) {
                if (!KNOWN_KEYS.contains(String.valueOf(key))) {
                    throw new IOException("plpgsql_check whitelist entry " + index
                            + " has unknown key: " + key);
                }
            }
            String schema = asString(index, "schema", entry.get("schema"));
            String function = asString(index, "function", entry.get("function"));
            String level = asString(index, "level", entry.get("level"));
            String statement = asString(index, "statement", entry.get("statement"));
            String message = asString(index, "message", entry.get("message"));
            if (schema == null && function == null && level == null && statement == null && message == null) {
                throw new IOException("plpgsql_check whitelist entries must set at least one of "
                        + "schema, function, level, statement or message");
            }
            allowed.add(new AllowedFinding(schema, function, level, statement, message));
        }
        return allowed;
    }

    private static String asString(int index, String key, Object value) throws IOException {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> || value instanceof Collection<?> || value.getClass().isArray()) {
            throw new IOException("plpgsql_check whitelist entry " + index + " field " + key
                    + " must be a scalar, got: " + value);
        }
        return value.toString();
    }

    private static String[] schemaNames(Collection<String> schemas) {
        Objects.requireNonNull(schemas, "schemas");
        if (schemas.isEmpty()) {
            throw new IllegalArgumentException("at least one schema is required");
        }
        for (String schema : schemas) {
            if (schema == null || schema.isBlank()) {
                throw new IllegalArgumentException("schema names must not be null or blank");
            }
        }
        return schemas.toArray(String[]::new);
    }

    /**
     * One warning or error reported by {@code plpgsql_check_function_tb}.
     *
     * @param schema    the function's schema
     * @param function  the function name
     * @param line      the line number the finding points at, or {@code -1} when
     *                  the analyser reports no line (for example a compilation
     *                  error)
     * @param level     the finding level (for example {@code error} or
     *                  {@code warning})
     * @param statement the PL/pgSQL statement type, or {@code null} when the
     *                  analyser does not identify one (for example a compilation
     *                  error); an allow-list entry that sets {@code statement}
     *                  cannot match such a finding
     * @param message   the finding message
     */
    public record Finding(String schema, String function, int line, String level,
                          String statement, String message) {

        /**
         * Formats the finding for an assertion message.
         *
         * @return a human-readable description
         */
        public String describe() {
            return schema + "." + function + ":" + line + ": " + level + ": " + message;
        }
    }

    /**
     * One accepted finding. A {@code null} field matches any value, so an entry
     * can be narrowed to the fields that identify it.
     *
     * @param schema    the function's schema, or {@code null}
     * @param function  the function name, or {@code null}
     * @param level     the finding level, or {@code null}
     * @param statement the PL/pgSQL statement type, or {@code null}
     * @param message   the finding message, or {@code null}
     */
    public record AllowedFinding(String schema, String function, String level,
                                 String statement, String message) {

        /**
         * Rejects an entry that sets none of the fields: it would match every
         * finding and silently pass the check.
         */
        public AllowedFinding {
            if (schema == null && function == null && level == null && statement == null && message == null) {
                throw new IllegalArgumentException("an allowed finding must set at least one of "
                        + "schema, function, level, statement or message");
            }
        }

        private static boolean matches(String expected, String actual) {
            return expected == null || expected.equals(actual);
        }

        /**
         * Returns whether this entry accepts the given finding.
         *
         * @param finding the finding to test
         * @return {@code true} when every non-null field matches
         */
        public boolean matches(Finding finding) {
            return matches(schema, finding.schema())
                    && matches(function, finding.function())
                    && matches(level, finding.level())
                    && matches(statement, finding.statement())
                    && matches(message, finding.message());
        }

        /**
         * Formats the entry for an assertion message.
         *
         * @return a human-readable description
         */
        public String describe() {
            return schema + "." + function + " " + level + ": " + message;
        }
    }

    /**
     * The result of {@link #check}: findings that were not allowed and entries
     * that matched nothing.
     *
     * @param unexpected findings no entry accepted
     * @param stale      entries that matched no finding
     */
    public record Report(List<Finding> unexpected, List<AllowedFinding> stale) {

        /**
         * Creates an immutable report.
         */
        public Report {
            unexpected = List.copyOf(unexpected);
            stale = List.copyOf(stale);
        }

        /**
         * Returns whether the check passed.
         *
         * @return {@code true} when there are no unexpected findings and no
         * stale entries
         */
        public boolean isEmpty() {
            return unexpected.isEmpty() && stale.isEmpty();
        }
    }
}
