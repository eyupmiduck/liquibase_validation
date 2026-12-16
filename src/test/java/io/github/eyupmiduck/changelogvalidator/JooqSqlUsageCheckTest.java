package io.github.eyupmiduck.changelogvalidator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link JooqSqlUsageCheck}: raw SQL against generated schemas,
 * generated objects and generated routines is reported, while idiomatic jOOQ,
 * allowed raw-SQL categories, comments/literals, templates and allow-listed
 * exceptions pass.
 */
class JooqSqlUsageCheckTest {

    @TempDir
    Path sourceRoot;

    private void write(String relative, String content) throws IOException {
        Path file = sourceRoot.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /**
     * Idiomatic jOOQ calls, DDL/session/lock/privilege/catalog SQL, allowed
     * EXPLAIN, SQL templates, comments and string literals are not violations,
     * and non-Java files are ignored.
     */
    @Test
    void acceptsIdiomaticJooqAndAllowedRawSqlCategories() throws IOException {
        write("Fixture.java", """
                class Fixture {
                    void test(DSLContext dsl, Statement statement) throws Exception {
                        dsl.fetchOne(MIGRATION_RUN.RUN_ID, MIGRATION_RUN.LABEL.eq("x"));
                        dsl.insertInto(MIGRATION_RUN).set(MIGRATION_RUN.LABEL, "x").execute();
                        dsl.execute("CREATE TABLE app.tmp (id bigint)");
                        dsl.execute("ALTER TABLE app.migration_run ADD COLUMN x integer");
                        dsl.execute("SET search_path = public, pg_catalog");
                        dsl.execute("GRANT SELECT ON app.migration_run TO someone");
                        dsl.execute("LOCK TABLE app.migration_run IN ACCESS EXCLUSIVE MODE");
                        dsl.fetchOne("SELECT pg_catalog.has_table_privilege('someone', 'app.migration_run', 'SELECT')");
                        dsl.fetchOne("SELECT 'app.migration_run'");
                        dsl.fetchOne("SELECT 1 /* app.migration_run */");
                        dsl.fetchOne("SELECT * FROM other.thing");
                        dsl.fetchOne("EXPLAIN (FORMAT JSON) SELECT * FROM app.migration_run");
                        statement.execute("SHOW search_path");
                        statement.execute("CREATE OR REPLACE FUNCTION f() RETURNS void LANGUAGE plpgsql AS $$ BEGIN PERFORM 1; END $$");
                        dsl.fetchOne("VALUES (1)");
                        dsl.fetchOne("?");
                        dsl.fetchOne(42);
                        dsl.fetchOne();
                        Routines.runMigrationChunks(dsl.configuration(), "UPDATE app.migration_run SET x = 1");
                    }
                }
                """);
        write("README.md", "not Java\n");

        JooqSqlUsageCheck.Report report = JooqSqlUsageCheck.inspect(
                sourceRoot, List.of("app"), List.of());

        assertEquals(1, report.scannedFiles());
        assertEquals(List.of(), report.unexpected());
        assertEquals(List.of(), report.staleAllowList());
    }

    /**
     * Raw DML/SELECT/CALL/CTE statements and quoted or case-insensitive schema
     * qualifiers against generated schemas are reported with their line and
     * compacted SQL.
     */
    @Test
    void reportsRawSqlAgainstGeneratedSchemasAndRoutines() throws IOException {
        write("Fixture.java", """
                class Fixture {
                    void test(DSLContext dsl, Statement statement) throws Exception {
                        dsl.fetchOne("SELECT * FROM app.migration_run");
                        statement.execute("CALL app.run_migration('x')");
                        dsl.fetch("WITH moved AS (UPDATE app.migration_boundary SET done = true RETURNING 1) SELECT * FROM moved");
                        dsl.query("SELECT * FROM \\"app\\".\\"migration_error\\"");
                        dsl.resultQuery("insert into APP.migration_run_leaf (id) values (1)");
                        dsl.prepareStatement("SELECT * FROM other.table JOIN app.migration_run USING (id)");
                    }
                }
                """);

        List<JooqSqlUsageCheck.Violation> violations =
                JooqSqlUsageCheck.findViolations(sourceRoot, List.of("app"));

        assertEquals(6, violations.size());
        assertEquals(List.of(3, 4, 5, 6, 7, 8),
                violations.stream().map(JooqSqlUsageCheck.Violation::line).toList());
        for (JooqSqlUsageCheck.Violation violation : violations) {
            assertEquals(Path.of("Fixture.java"), violation.file());
            assertTrue(violation.message().contains("generated object app"), violation.message());
            assertTrue(violation.describe().contains("Fixture.java:"), violation.describe());
        }
        assertTrue(violations.getFirst().sql().startsWith("SELECT * FROM app.migration_run"));
        assertEquals("SELECT * FROM app.migration_run",
                JooqSqlUsageCheck.findViolations(sourceRoot, List.of("APP"))
                        .getFirst().sql());
    }

    /**
     * Local variables, string concatenation, casts, parenthesized expressions,
     * same-file helper returns and conditional expressions are resolved into the
     * SQL text, while unresolved and recursive expressions are ignored.
     */
    @Test
    void resolvesVariablesConcatenationAndHelperReturns() throws IOException {
        write("Fixture.java", """
                class Fixture {
                    static String self() {
                        return self();
                    }
                    static String wrapped() {
                        return ("CREATE TABLE app.tmp (id int)");
                    }
                    static String query() {
                        return "SELECT * FROM app.migration_run";
                    }
                    static String branch(boolean first) {
                        return first ? "CALL app.first()" : "SELECT app.second()";
                    }
                    void test(DSLContext dsl, Statement statement, String unknown) {
                        String local = "UPDATE " + "app." + "migration_error SET x = 1";
                        dsl.execute(local);
                        statement.execute(query());
                        dsl.fetchOne(branch(true));
                        dsl.execute((String) "DELETE FROM app.migration_run");
                        dsl.execute(wrapped());
                        dsl.execute(self());
                        dsl.execute("SELECT * FROM " + unknown);
                        dsl.execute("SELECT * FROM " + external());
                    }
                }
                """);

        List<JooqSqlUsageCheck.Violation> violations =
                JooqSqlUsageCheck.findViolations(sourceRoot, List.of("app"));

        assertEquals(4, violations.size());
        List<String> sqls = violations.stream().map(JooqSqlUsageCheck.Violation::sql).toList();
        assertTrue(sqls.contains("UPDATE app.migration_error SET x = 1"), sqls.toString());
        assertTrue(sqls.contains("SELECT * FROM app.migration_run"), sqls.toString());
        assertTrue(sqls.stream().anyMatch(sql -> sql.contains("CALL app.first()")
                && sql.contains("SELECT app.second()")), sqls.toString());
        assertTrue(sqls.contains("DELETE FROM app.migration_run"), sqls.toString());
    }

    /**
     * Class fields, lambda scopes, uninitialized locals and non-string literals
     * are handled without false positives, and a variable in a lambda is still
     * resolved through the enclosing class/block scopes.
     */
    @Test
    void resolvesFieldsAndScopesWithoutReportingUnresolvedValues() throws IOException {
        write("Fixture.java", """
                class Fixture {
                    static final String TEMPLATE = "SELECT * FROM app.migration_run";
                    void test(DSLContext dsl) {
                        Runnable task = () -> {
                            dsl.fetchOne(TEMPLATE);
                        };
                        String uninitialized;
                        dsl.execute(uninitialized);
                        dsl.execute("SELECT * FROM " + missing);
                    }
                }
                """);

        List<JooqSqlUsageCheck.Violation> violations =
                JooqSqlUsageCheck.findViolations(sourceRoot, List.of("app"));

        assertEquals(1, violations.size());
        assertTrue(violations.getFirst().sql().contains("SELECT * FROM app.migration_run"));
    }

    /**
     * A matching allow-list entry suppresses a violation; an entry that matches
     * nothing is reported as stale; all entries that match are recorded.
     */
    @Test
    void appliesAllowListAndReportsStaleEntries() throws IOException {
        write("sub/Fixture.java", """
                class Fixture {
                    void test(DSLContext dsl) {
                        dsl.fetchOne("SELECT * FROM app.migration_run");
                    }
                }
                """);
        JooqSqlUsageCheck.AllowedRawSql matching = new JooqSqlUsageCheck.AllowedRawSql(
                Path.of("sub", "Fixture.java"), "FROM app.migration_run",
                "exercises a deliberate malformed-input error path");
        JooqSqlUsageCheck.AllowedRawSql alsoMatching = new JooqSqlUsageCheck.AllowedRawSql(
                Path.of("sub", ".", "Fixture.java"), "SELECT * FROM app",
                "second matching entry");
        JooqSqlUsageCheck.AllowedRawSql stale = new JooqSqlUsageCheck.AllowedRawSql(
                Path.of("sub", "Fixture.java"), "FROM app.other", "removed exception");

        JooqSqlUsageCheck.Report accepted = JooqSqlUsageCheck.inspect(
                sourceRoot, List.of("app"), List.of(matching, alsoMatching));
        assertEquals(List.of(), accepted.unexpected());
        assertEquals(List.of(), accepted.staleAllowList());
        assertTrue(matching.describe().contains("deliberate malformed-input"));

        JooqSqlUsageCheck.Report rejected = JooqSqlUsageCheck.inspect(
                sourceRoot, List.of("app"), List.of(stale));
        assertEquals(1, rejected.unexpected().size());
        assertEquals(List.of(stale), rejected.staleAllowList());
        assertTrue(stale.describe().contains("removed exception"));
    }

    /**
     * Configured generated object names catch unqualified raw SQL, and configured
     * extra execution methods are inspected.
     */
    @Test
    void supportsGeneratedObjectNamesAndAdditionalRawSqlMethods() throws IOException {
        write("Fixture.java", """
                class Fixture {
                    void test(Helper helper, DSLContext dsl) {
                        helper.runSql("SELECT * FROM migration_run");
                        helper.runSql("SELECT * FROM unrelated");
                        dsl.fetchOne("SELECT * FROM migration_run WHERE id = 1");
                    }
                }
                """);
        Set<String> methods = new java.util.LinkedHashSet<>(
                JooqSqlUsageCheck.defaultRawSqlMethods());
        methods.add("runSql");
        JooqSqlUsageCheck.Options options = new JooqSqlUsageCheck.Options(
                Set.of("app"), Set.of("migration_run"), methods);

        JooqSqlUsageCheck.Report report = JooqSqlUsageCheck.inspect(
                sourceRoot, options, List.of());

        assertEquals(2, report.unexpected().size());
        assertTrue(report.unexpected().stream().allMatch(
                violation -> violation.message().contains("generated object migration_run")));
    }

    /**
     * The default raw-SQL method set is exposed as an immutable set containing
     * the jOOQ and JDBC execution methods.
     */
    @Test
    void exposesImmutableDefaultRawSqlMethods() {
        Set<String> methods = JooqSqlUsageCheck.defaultRawSqlMethods();

        assertTrue(methods.containsAll(Set.of("fetchOne", "execute", "query",
                "prepareStatement", "addBatch")));
        assertThrows(UnsupportedOperationException.class, () -> methods.add("other"));
    }

    /**
     * Invalid options, allow-list entries, violations, reports and inputs fail
     * fast instead of silently weakening the check.
     */
    @Test
    void rejectsInvalidInputs() throws IOException {
        Path empty = Files.createDirectory(sourceRoot.resolve("empty"));
        JooqSqlUsageCheck.Report emptyReport = JooqSqlUsageCheck.inspect(empty, List.of("app"), List.of());
        assertEquals(0, emptyReport.scannedFiles());
        assertEquals(List.of(), emptyReport.unexpected());

        assertThrows(NullPointerException.class, () -> JooqSqlUsageCheck.inspect(
                null, List.of("app"), List.of()));
        assertThrows(NullPointerException.class, () -> JooqSqlUsageCheck.inspect(
                sourceRoot, (JooqSqlUsageCheck.Options) null, List.of()));
        assertThrows(NullPointerException.class, () -> JooqSqlUsageCheck.inspect(
                sourceRoot, List.of("app"), null));
        assertThrows(NullPointerException.class, () -> JooqSqlUsageCheck.inspect(
                sourceRoot, List.of("app"),
                java.util.Arrays.asList((JooqSqlUsageCheck.AllowedRawSql) null)));
        assertThrows(IOException.class, () -> JooqSqlUsageCheck.inspect(
                sourceRoot.resolve("missing"), List.of("app"), List.of()));

        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.Options(
                Set.of(), Set.of(), JooqSqlUsageCheck.defaultRawSqlMethods()));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.Options(
                Set.of(" "), Set.of(), JooqSqlUsageCheck.defaultRawSqlMethods()));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.Options(
                Set.of("app"), Set.of(""), Set.of("fetch")));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.Options(
                Set.of("app"), Set.of(), Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.Options(
                Set.of("app"), Set.of(), Set.of(" ")));
        assertThrows(NullPointerException.class, () -> new JooqSqlUsageCheck.Options(
                null, Set.of(), Set.of("fetch")));
        assertThrows(NullPointerException.class, () -> JooqSqlUsageCheck.Options.forSchemas(null));

        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.AllowedRawSql(
                Path.of("/abs/Fixture.java"), "x", "reason"));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.AllowedRawSql(
                Path.of("..", "Fixture.java"), "x", "reason"));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.AllowedRawSql(
                Path.of(""), "x", "reason"));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.AllowedRawSql(
                Path.of("Fixture.java"), " ", "reason"));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.AllowedRawSql(
                Path.of("Fixture.java"), "x", " "));
        assertThrows(NullPointerException.class, () -> new JooqSqlUsageCheck.AllowedRawSql(
                null, "x", "reason"));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.Violation(
                Path.of("Fixture.java"), 0, "sql", "message"));
        assertThrows(NullPointerException.class, () -> new JooqSqlUsageCheck.Violation(
                null, 1, "sql", "message"));
        assertThrows(IllegalArgumentException.class, () -> new JooqSqlUsageCheck.Report(
                List.of(), List.of(), -1));

        write("broken/Broken.java", "class Broken { void x( { }");
        IOException parseFailure = assertThrows(IOException.class,
                () -> JooqSqlUsageCheck.findViolations(sourceRoot, List.of("app")));
        assertTrue(parseFailure.getMessage().contains("cannot parse"), parseFailure.getMessage());
        assertFalse(parseFailure.getMessage().isBlank());
    }
}
