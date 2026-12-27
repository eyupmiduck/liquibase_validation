package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.*;
import io.github.eyupmiduck.changelogvalidator.linter.config.LinterConfig;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.model.ChangeSet;
import io.github.eyupmiduck.changelogvalidator.linter.model.SqlSource;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatementSplitter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link DynamicSqlRule}: a routine body that uses {@code EXECUTE} is
 * reported, a body without dynamic SQL is accepted, and the rule is opt-in.
 */
class DynamicSqlRuleTest {

    private static final Path FILE = RuleTestSupport.FILE;

    @TempDir
    Path tempDir;


    private static RuleContext context(SqlUnit... units) {
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, true,
                null, null, null, List.of(), true, List.of());
        return new RuleContext(changeSet, List.of(units), List.of());
    }

    /**
     * A routine body that uses {@code EXECUTE} is reported at the EXECUTE token.
     */
    @Test
    void reportsDynamicSql() {
        List<Rule.Violation> violations = new DynamicSqlRule().check(context(RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY,
                "CREATE FUNCTION foo() RETURNS void AS $$ BEGIN EXECUTE format('DROP TABLE %I', 't'); END; $$ LANGUAGE plpgsql;")));

        assertEquals(1, violations.size());
        Rule.Violation violation = violations.getFirst();
        assertEquals("EXECUTE", violation.statement());
        assertTrue(violation.message().contains("static rules cannot see"));
        assertEquals(FILE, violation.file());
    }

    /**
     * A body without {@code EXECUTE} is accepted, and inline/file SQL is not
     * this rule's concern.
     */
    @Test
    void ignoresBodiesWithoutDynamicSql() {
        assertTrue(new DynamicSqlRule().check(context(RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY,
                "CREATE FUNCTION foo() RETURNS int AS $$ BEGIN RETURN 1; END; $$ LANGUAGE plpgsql;"))).isEmpty());

        SqlUnit inline = new SqlUnit(new SqlSource(SqlSource.Kind.INLINE_SQL, null, "SELECT 'EXECUTE';", true, ";", false, null),
                Path.of("/db/changes.xml"), "SELECT 'EXECUTE';", SqlLexer.tokenize("SELECT 'EXECUTE';"),
                SqlStatementSplitter.split("SELECT 'EXECUTE';"));
        assertTrue(new DynamicSqlRule().check(context(inline)).isEmpty());
    }

    /**
     * A source that declares several routines contributes every body, and every
     * EXECUTE in a body is reported.
     */
    @Test
    void reportsEveryBodyAndEveryExecute() {
        String sql = "CREATE FUNCTION a() RETURNS void AS $$ BEGIN EXECUTE 'DROP TABLE a'; END; $$ LANGUAGE plpgsql;"
                + " CREATE FUNCTION b() RETURNS void AS $$ BEGIN EXECUTE 'DROP TABLE b'; EXECUTE 'DROP TABLE c'; END; $$"
                + " LANGUAGE plpgsql;";

        List<Rule.Violation> violations = new DynamicSqlRule()
                .check(context(RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY, sql)));

        assertEquals(3, violations.size());
    }

    /**
     * The reported position uses the lexer's line rules (a bare CR is a line
     * break) and counts a surrogate pair as one column.
     */
    @Test
    void reportsLexerCompatiblePositions() {
        Rule.Violation carriageReturn = new DynamicSqlRule().check(context(RuleTestSupport.unit(
                        SqlSource.Kind.ROUTINE_BODY,
                        "CREATE FUNCTION f() RETURNS void AS $$\rBEGIN\r  EXECUTE 'x';\rEND; $$ LANGUAGE plpgsql;")))
                .getFirst();
        assertEquals(3, carriageReturn.line());
        assertEquals(3, carriageReturn.column());

        Rule.Violation astral = new DynamicSqlRule().check(context(RuleTestSupport.unit(
                SqlSource.Kind.ROUTINE_BODY,
                "CREATE FUNCTION f() RETURNS void AS $$😀 EXECUTE 'x';$$ LANGUAGE plpgsql;"))).getFirst();
        assertEquals(1, astral.line());
        assertEquals(41, astral.column());
    }

    /**
     * A legacy single-quoted body is still scanned, even though the body
     * extractor only re-lexes dollar-quoted bodies.
     */
    @Test
    void reportsDynamicSqlInALegacySingleQuotedBody() {
        List<Rule.Violation> violations = new DynamicSqlRule().check(context(RuleTestSupport.unit(
                SqlSource.Kind.ROUTINE_BODY,
                "CREATE FUNCTION app.f() RETURNS void AS 'BEGIN EXECUTE ''DROP TABLE t''; END'"
                        + " LANGUAGE plpgsql;")));

        assertEquals(1, violations.size());
        assertEquals("EXECUTE", violations.getFirst().statement());
    }

    /**
     * The legacy fallback only scans the AS string of the routine declaration,
     * not an unrelated AS string in the same unit.
     */
    @Test
    void scansOnlyTheDeclarationsSingleQuotedBody() {
        List<Rule.Violation> violations = new DynamicSqlRule().check(context(RuleTestSupport.unit(
                SqlSource.Kind.ROUTINE_BODY,
                "CREATE FUNCTION app.f() RETURNS void AS 'BEGIN EXECUTE ''DROP TABLE t''; END'"
                        + " LANGUAGE plpgsql; SELECT 1 AS 'EXECUTE next';")));

        assertEquals(1, violations.size());
    }

    /**
     * A routine declared inside a {@code <sql>} or {@code <sqlFile>} source is
     * scanned for dynamic SQL like a {@code createProcedure} source.
     */
    @Test
    void checksRoutinesDeclaredInInlineAndFileSql() {
        String sql = """
                CREATE OR REPLACE FUNCTION app.f(x int) RETURNS SETOF app.t LANGUAGE plpgsql AS $$
                DECLARE total int;
                BEGIN RETURN QUERY SELECT * FROM app.t; COMMIT; EXECUTE 'x'; END $$;""";
        for (SqlSource.Kind kind : List.of(SqlSource.Kind.INLINE_SQL, SqlSource.Kind.SQL_FILE)) {
            assertEquals(1, new DynamicSqlRule().check(context(RuleTestSupport.unit(kind, sql))).size(),
                    kind.name());
        }
    }

    /**
     * The allow-list applies to the legacy single-quoted body too.
     */
    @Test
    void skipsAnAllowListedRoutineWithASingleQuotedBody() {
        String sql = "CREATE FUNCTION app.f() RETURNS void AS 'BEGIN EXECUTE ''DROP TABLE t''; END'"
                + " LANGUAGE plpgsql;";

        assertTrue(new DynamicSqlRule(Set.of("app.f"))
                .check(context(RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY, sql))).isEmpty());
    }

    /**
     * A routine or parameter named execute in the declaration header is not
     * dynamic SQL; only the body after AS is scanned.
     */
    @Test
    void ignoresExecuteInTheDeclarationHeader() {
        assertTrue(new DynamicSqlRule().check(context(RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY,
                "CREATE FUNCTION execute() RETURNS int AS $$ BEGIN RETURN 1; END; $$ LANGUAGE plpgsql;"))).isEmpty());
        assertTrue(new DynamicSqlRule().check(context(RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY,
                "CREATE FUNCTION f(execute int) RETURNS int AS $$ BEGIN RETURN $1; END; $$ LANGUAGE plpgsql;"))).isEmpty());
    }

    /**
     * A bare routine body is scanned whole even when it contains an
     * AS-introduced string, so dynamic SQL elsewhere in the body is reported.
     */
    @Test
    void scansABareBodyWholeEvenWhenItContainsAnAsString() {
        List<Rule.Violation> violations = new DynamicSqlRule().check(context(RuleTestSupport.unit(
                SqlSource.Kind.ROUTINE_BODY,
                "BEGIN SELECT 1 AS 'one'; EXECUTE format('DROP TABLE %I', 't'); END;")));

        assertEquals(1, violations.size());
    }

    /**
     * The rule is opt-in, informational, and reports through the engine when
     * included.
     */
    @Test
    void isOptInAndInformational() throws IOException {
        assertEquals(Severity.INFO, new DynamicSqlRule().defaultSeverity());

        Path body = tempDir.resolve("foo.sql");
        Files.writeString(body, "CREATE FUNCTION foo() RETURNS void AS $$ BEGIN EXECUTE 'DROP TABLE t'; END; $$ LANGUAGE plpgsql;");
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, true, null, null, null,
                List.of(new SqlSource(SqlSource.Kind.ROUTINE_BODY, body, null, false, ";", false, null)),
                true, List.of());
        assertTrue(Linter.withRules(List.of(new DynamicSqlRule())).lint(List.of(changeSet)).isEmpty());

        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(), List.of(DynamicSqlRule.ID), Map.of());
        Linter linter = new Linter(List.of(new DynamicSqlRule()), config);
        assertEquals(1, linter.lint(List.of(changeSet)).size());
    }

    /**
     * An allow-listed routine is skipped, while the same body with no allow-list
     * is reported.
     */
    @Test
    void skipsAnAllowListedRoutine() {
        String sql = "CREATE FUNCTION ddl_utils_lib.alter_table(i_x text) RETURNS void AS $$"
                + " BEGIN EXECUTE i_x; END; $$ LANGUAGE plpgsql;";

        assertEquals(1, new DynamicSqlRule().check(context(RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY, sql))).size());
        assertTrue(new DynamicSqlRule(Set.of("ddl_utils_lib.alter_table"))
                .check(context(RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY, sql))).isEmpty());
    }

    /**
     * A bare body has no routine name, so it cannot be allow-listed.
     */
    @Test
    void cannotAllowListABareBody() {
        String sql = "BEGIN EXECUTE 'DROP TABLE t'; END;";
        assertEquals(1, new DynamicSqlRule(Set.of("anything"))
                .check(context(RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY, sql))).size());
    }

    /**
     * The allow-list is read from the rule options through {@link Rules#all}.
     */
    @Test
    void readsTheAllowListFromTheConfiguration() throws IOException {
        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(), List.of(DynamicSqlRule.ID),
                Map.of(DynamicSqlRule.ID, new LinterConfig.RuleSettings(null,
                        Map.of("allowedRoutines", List.of(" app.foo ")))));
        String sql = "CREATE FUNCTION app.foo() RETURNS void AS $$ BEGIN EXECUTE 'DROP TABLE t'; END;"
                + " $$ LANGUAGE plpgsql;";
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, true, null, null, null,
                List.of(new SqlSource(SqlSource.Kind.ROUTINE_BODY, null, sql, false, ";", false, null)),
                true, List.of());

        assertTrue(new Linter(Rules.all(config), List.of(), config).lint(List.of(changeSet)).stream()
                .noneMatch(finding -> finding.ruleId().equals(DynamicSqlRule.ID)));
    }
}
