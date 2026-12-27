package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.*;
import io.github.eyupmiduck.changelogvalidator.linter.config.LinterConfig;
import io.github.eyupmiduck.changelogvalidator.linter.model.ChangeSet;
import io.github.eyupmiduck.changelogvalidator.linter.model.SqlSource;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link RequireRollbackRule}: a changeset without a rollback is
 * reported, while one with a rollback (including a reference rollback) or a
 * {@code runOnChange} routine body is accepted.
 */
class RequireRollbackRuleTest {

    private static final Path FILE = RuleTestSupport.FILE;

    private static RuleContext context(boolean runOnChange, boolean rollbackDefined, SqlSource.Kind... kinds) {
        List<SqlUnit> forward = List.of(kinds).stream()
                .map(kind -> RuleTestSupport.unit(kind, "CREATE TABLE t (c int);"))
                .toList();
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, runOnChange,
                null, null, null, List.of(), rollbackDefined, List.of());
        return new RuleContext(changeSet, forward, List.of());
    }


    /**
     * A changeset without a rollback is reported.
     */
    @Test
    void reportsMissingRollback() {
        List<Rule.Violation> violations = new RequireRollbackRule()
                .check(context(false, false, SqlSource.Kind.SQL_FILE));

        assertEquals(1, violations.size());
        assertTrue(violations.getFirst().message().contains("no rollback"));
        assertEquals(Path.of("/changelog.xml"), violations.getFirst().file());
    }

    /**
     * A declared rollback is accepted, including an empty or reference rollback.
     */
    @Test
    void acceptsDeclaredRollback() {
        assertTrue(new RequireRollbackRule().check(context(false, true, SqlSource.Kind.SQL_FILE)).isEmpty());
    }

    /**
     * A {@code runOnChange} stored routine body needs no rollback (re-running the
     * body replaces it), but a {@code runOnChange} SQL changeset still does.
     */
    @Test
    void exemptsRunOnChangeRoutineBodiesOnly() {
        SqlUnit routine = RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY,
                "CREATE OR REPLACE FUNCTION f() RETURNS void AS $$ $$;");
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, true,
                null, null, null, List.of(routine.source()), false, List.of());
        assertTrue(new RequireRollbackRule()
                .check(new RuleContext(changeSet, List.of(routine), List.of())).isEmpty());

        assertEquals(1, new RequireRollbackRule()
                .check(context(true, false, SqlSource.Kind.SQL_FILE)).size());
        assertEquals(1, new RequireRollbackRule()
                .check(context(false, false, SqlSource.Kind.ROUTINE_BODY)).size());
    }

    /**
     * A routine changeset that also carries top-level DDL is not exempt from
     * the rollback requirement, while a routine declaration with its
     * {@code COMMENT ON} remains a routine definition.
     */
    @Test
    void doesNotExemptRoutineFilesWithTopLevelDdl() {
        SqlUnit ddl = RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY,
                "CREATE OR REPLACE FUNCTION f() RETURNS void AS $$ $$;\n"
                        + "ALTER TABLE app.orders ADD COLUMN note text;");
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, true,
                null, null, null, List.of(ddl.source()), false, List.of());
        assertEquals(1, new RequireRollbackRule()
                .check(new RuleContext(changeSet, List.of(ddl), List.of())).size());

        SqlUnit commented = RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY,
                "CREATE OR REPLACE FUNCTION f() RETURNS void AS $$ $$;\nCOMMENT ON FUNCTION f IS 'f';");
        ChangeSet commentedChangeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, true,
                null, null, null, List.of(commented.source()), false, List.of());
        assertTrue(new RequireRollbackRule()
                .check(new RuleContext(commentedChangeSet, List.of(commented), List.of())).isEmpty());
    }

    /**
     * Only the sources PostgreSQL actually runs decide whether a runOnChange
     * changeset is a routine body, so a routine plus another database's SQL is
     * still exempt.
     */
    @Test
    void exemptsRoutineBodiesAlongsideOtherDatabaseSources() {
        SqlUnit routine = RuleTestSupport.unit(SqlSource.Kind.ROUTINE_BODY, "CREATE FUNCTION f() RETURNS void AS $$ $$");
        SqlUnit oracle = RuleTestSupport.unit("CREATE TABLE t (c int);", "oracle");
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, true,
                null, null, null, List.of(routine.source(), oracle.source()), false, List.of());

        assertTrue(new RequireRollbackRule()
                .check(new RuleContext(changeSet, List.of(routine, oracle), List.of())).isEmpty());
    }

    /**
     * A changeset or source scoped to another database does not need a rollback
     * on the PostgreSQL target.
     */
    @Test
    void ignoresChangesetsForAnotherDatabase() {
        SqlUnit oracle = RuleTestSupport.unit("CREATE TABLE t (c int);", "oracle");
        ChangeSet sourceScoped = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(oracle.source()), false, List.of());

        assertTrue(new RequireRollbackRule()
                .check(new RuleContext(sourceScoped, List.of(oracle), List.of())).isEmpty());

        ChangeSet changeSetScoped = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                "oracle", null, null, List.of(), false, List.of());
        assertTrue(new RequireRollbackRule().check(new RuleContext(changeSetScoped,
                List.of(RuleTestSupport.unit("CREATE TABLE t (c int);")), List.of())).isEmpty());
    }

    /**
     * The rule warns by default, is opt-in, and reports through the engine when
     * included.
     */
    @Test
    void warnsByDefaultThroughTheEngine() throws Exception {
        assertEquals(Severity.WARNING, new RequireRollbackRule().defaultSeverity());

        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null,
                List.of(new SqlSource(SqlSource.Kind.INLINE_SQL, null, "CREATE TABLE t (c int);", true, ";", true, null)),
                false, List.of());
        assertTrue(Linter.withRules(List.of(new RequireRollbackRule())).lint(List.of(changeSet)).isEmpty());

        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(), List.of(RequireRollbackRule.ID), Map.of());
        List<Finding> findings = new Linter(List.of(new RequireRollbackRule()), config).lint(List.of(changeSet));

        assertEquals(1, findings.size());
        assertEquals(RequireRollbackRule.ID, findings.getFirst().ruleId());
        assertEquals(Severity.WARNING, findings.getFirst().severity());
    }
}
