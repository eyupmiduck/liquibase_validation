package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.*;
import io.github.eyupmiduck.changelogvalidator.linter.model.ChangeSet;
import io.github.eyupmiduck.changelogvalidator.linter.model.SqlSource;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link BlockRawAlterTableRule}: a raw {@code ALTER TABLE} is reported
 * with the table and a suggested wrapper, non-ALTER statements and routine bodies
 * are accepted, and the rule is an error by default.
 */
class BlockRawAlterTableRuleTest {

    private static final Path FILE = RuleTestSupport.FILE;


    private static RuleContext context(SqlUnit unit) {
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(), true, List.of());
        return new RuleContext(changeSet, List.of(unit), List.of());
    }

    private static List<Rule.Violation> check(String sql) {
        return new BlockRawAlterTableRule().check(context(RuleTestSupport.unit(SqlSource.Kind.INLINE_SQL, sql)));
    }

    /**
     * A raw {@code ALTER TABLE ... ADD COLUMN} names the table and points at the
     * add-column wrapper.
     */
    @Test
    void reportsAddColumn() {
        List<Rule.Violation> violations = check("ALTER TABLE ddl_utils.example ADD COLUMN c int;");

        assertEquals(1, violations.size());
        Rule.Violation violation = violations.getFirst();
        assertEquals("ALTER TABLE", violation.statement());
        assertTrue(violation.message().contains("raw ALTER TABLE on ddl_utils.example"));
        assertTrue(violation.message().contains("ddl_utils.add_column"));
        assertEquals(FILE, violation.file());
        assertEquals(1, violation.line());
        assertEquals(1, violation.column());
    }

    /**
     * The suggested wrapper tracks the clause: DROP NOT NULL, SET NOT NULL,
     * foreign key, check, drop column/constraint, rename, and a generic fallback.
     */
    @Test
    void suggestsTheMatchingWrapper() {
        assertTrue(check("ALTER TABLE t ALTER COLUMN c DROP NOT NULL;").getFirst().message().contains("ddl_utils.drop_not_null"));
        assertTrue(check("ALTER TABLE t ALTER COLUMN c SET NOT NULL;").getFirst().message().contains("ddl_utils.ensure_not_null"));
        assertTrue(check("ALTER TABLE t ADD CONSTRAINT fk FOREIGN KEY (c) REFERENCES u (id);")
                .getFirst().message().contains("ddl_utils.add_foreign_key"));
        assertTrue(check("ALTER TABLE t ADD CONSTRAINT ck CHECK (c > 0);").getFirst().message().contains("ddl_utils.add_check_constraint"));
        assertTrue(check("ALTER TABLE t DROP COLUMN c;").getFirst().message().contains("ddl_utils.drop_column"));
        assertTrue(check("ALTER TABLE t DROP CONSTRAINT ck;").getFirst().message().contains("ddl_utils.drop_constraint"));
        assertTrue(check("ALTER TABLE t RENAME COLUMN a TO b;").getFirst().message().contains("ddl_utils.rename_column"));
        assertTrue(check("ALTER TABLE t RENAME CONSTRAINT a TO b;")
                .getFirst().message().contains("ddl_utils.rename_constraint"));
        assertTrue(check("ALTER TABLE t RENAME TO t2;").getFirst().message().contains("ddl_utils.rename_table"));
        assertTrue(check("ALTER TABLE t ADD CONSTRAINT pk PRIMARY KEY (c);")
                .getFirst().message().contains("ddl_utils.add_primary_key_using_index"));
        assertTrue(check("ALTER TABLE t ADD CONSTRAINT uq UNIQUE (c);")
                .getFirst().message().contains("ddl_utils.add_unique_constraint_using_index"));
        assertTrue(check("ALTER TABLE t ADD PRIMARY KEY (c);")
                .getFirst().message().contains("ddl_utils.add_primary_key_using_index"));
        assertTrue(check("ALTER TABLE t ADD UNIQUE (c);")
                .getFirst().message().contains("ddl_utils.add_unique_constraint_using_index"));
        assertTrue(check("ALTER TABLE t SET (fillfactor = 70);").getFirst().message().contains("matching ddl_utils"));
    }

    /**
     * The table name ends at the table identifier, so following keywords are not
     * appended to it.
     */
    @Test
    void reportsOnlyTheTableName() {
        String message = check("ALTER TABLE t ADD COLUMN c int;").getFirst().message();

        assertTrue(message.contains("on t "), message);
        assertFalse(message.contains("taddcolumn"), message);
    }

    /**
     * IF EXISTS and ONLY prefixes are skipped when extracting the table name,
     * and the finding points at the ALTER token on its line and column.
     */
    @Test
    void handlesIfExistsAndOnlyAndReportsAlterLocation() {
        List<Rule.Violation> ifExists = check("ALTER TABLE IF EXISTS s.t ADD COLUMN c int;");
        assertEquals(1, ifExists.size());
        assertTrue(ifExists.getFirst().message().contains("on s.t "), ifExists.getFirst().message());

        List<Rule.Violation> only = check("ALTER TABLE ONLY s.t\n  ADD COLUMN c int;");
        assertEquals(1, only.size());
        assertTrue(only.getFirst().message().contains("on s.t "), only.getFirst().message());
        assertEquals(1, only.getFirst().line());
        assertEquals(1, only.getFirst().column());

        List<Rule.Violation> both = check("SELECT 1;\nALTER TABLE IF EXISTS ONLY app.t\n  ADD COLUMN c int;");
        assertEquals(1, both.size());
        Rule.Violation violation = both.getFirst();
        assertTrue(violation.message().contains("on app.t "), violation.message());
        assertEquals(2, violation.line());
        assertEquals(1, violation.column());
    }

    /**
     * A schema-qualified and a quoted table name are described by their
     * normalized parts.
     */
    @Test
    void normalizesTheTableName() {
        assertTrue(check("ALTER TABLE Public.Example ADD COLUMN c int;")
                .getFirst().message().contains("on public.example"));
        assertTrue(check("ALTER TABLE \"Example\" ADD COLUMN c int;")
                .getFirst().message().contains("on Example"));
    }

    /**
     * A statement that is not an {@code ALTER TABLE}, and {@code ALTER} of
     * something else, are accepted.
     */
    @Test
    void ignoresNonAlterTableStatements() {
        assertTrue(check("CREATE TABLE t (c int);").isEmpty());
        assertTrue(check("ALTER INDEX idx RENAME TO idx2;").isEmpty());
    }

    /**
     * An {@code ALTER TABLE} in a source scoped to another database is not a
     * PostgreSQL concern.
     */
    @Test
    void ignoresSourcesForAnotherDatabase() {
        RuleContext context = RuleTestSupport.context(
                RuleTestSupport.changeSet(true, false, null, false),
                RuleTestSupport.unit("ALTER TABLE t ADD COLUMN c int;", "oracle"));

        assertTrue(new BlockRawAlterTableRule().check(context).isEmpty());
    }

    /**
     * A dollar-quoted routine body is opaque, so an {@code ALTER TABLE} inside
     * the body is not a caller's raw statement and is not reported.
     */
    @Test
    void ignoresAlterTableInsideAdollarQuotedRoutineBody() {
        List<Rule.Violation> forward = new BlockRawAlterTableRule().check(context(RuleTestSupport.unit(
                SqlSource.Kind.ROUTINE_BODY,
                "CREATE FUNCTION foo() RETURNS void AS $$ BEGIN ALTER TABLE t ADD COLUMN c int; END; $$ LANGUAGE plpgsql;")));

        assertTrue(forward.isEmpty());
    }

    /**
     * A top-level {@code ALTER TABLE} beside a routine declaration in a
     * {@code createProcedure} file is not part of the routine body and is
     * reported with its own line.
     */
    @Test
    void reportsTopLevelAlterTableInARoutineFile() {
        List<Rule.Violation> violations = new BlockRawAlterTableRule().check(context(RuleTestSupport.unit(
                SqlSource.Kind.ROUTINE_BODY,
                """
                        CREATE OR REPLACE FUNCTION app.f() RETURNS int LANGUAGE sql AS $$ SELECT 1 $$;
                        ALTER TABLE app.orders ADD COLUMN note text;
                        COMMENT ON FUNCTION app.f IS 'f';""")));

        assertEquals(1, violations.size(), violations.toString());
        assertEquals(2, violations.getFirst().line());
        assertTrue(violations.getFirst().message().contains("on app.orders"));
    }

    /**
     * An {@code ALTER TABLE} inside an anonymous {@code DO} block is re-lexed
     * and reported, rather than hidden inside one opaque dollar string.
     */
    @Test
    void reportsAlterTableInsideADoBlock() {
        List<Rule.Violation> violations = check(
                "DO $$ BEGIN ALTER TABLE dml_utils_data.migration_run ADD COLUMN note text; END $$;");

        assertEquals(1, violations.size(), violations.toString());
        assertTrue(violations.getFirst().message().contains("on dml_utils_data.migration_run"));
        assertEquals(1, violations.getFirst().line());
    }

    /**
     * An {@code ALTER TABLE} after another command in an unsplit source is still
     * reported.
     */
    @Test
    void reportsAlterTableInAnUnsplitSource() {
        RuleContext context = RuleTestSupport.context(
                RuleTestSupport.changeSet(true, false, null, false),
                RuleTestSupport.unsplitUnit("SELECT 1; ALTER TABLE t ADD COLUMN c int;"));

        List<Rule.Violation> violations = new BlockRawAlterTableRule().check(context);

        assertEquals(1, violations.size());
        assertTrue(violations.getFirst().message().contains("raw ALTER TABLE on t"));
    }

    /**
     * A source whose SQL is not split (an empty {@code endDelimiter}) can put an
     * {@code ALTER TABLE} after another command; the phrase is found at any token
     * position, and the hint and location belong to that command.
     */
    @Test
    void reportsAlterTableAfterAnotherCommandInAnUnsplitSource() {
        RuleContext context = RuleTestSupport.context(
                RuleTestSupport.changeSet(true, false, null, false),
                RuleTestSupport.unit("CREATE TABLE t (id int);\nALTER TABLE t ADD COLUMN c int;", true, ""));

        List<Rule.Violation> violations = new BlockRawAlterTableRule().check(context);

        assertEquals(1, violations.size());
        Rule.Violation violation = violations.getFirst();
        assertTrue(violation.message().contains("raw ALTER TABLE on t"), violation.message());
        assertTrue(violation.message().contains("ddl_utils.add_column"), violation.message());
        assertEquals(2, violation.line());
        assertEquals(1, violation.column());
    }

    /**
     * The hint is bounded at the end of the {@code ALTER TABLE} command, so a
     * later command's {@code FOREIGN KEY} does not change the suggestion.
     */
    @Test
    void boundsTheHintAtTheEndOfTheAlterTableCommand() {
        RuleContext context = RuleTestSupport.context(
                RuleTestSupport.changeSet(true, false, null, false),
                RuleTestSupport.unit("ALTER TABLE t ADD COLUMN c int;\n"
                        + "CREATE TABLE u (id int, FOREIGN KEY (id) REFERENCES v (id));", true, ""));

        List<Rule.Violation> violations = new BlockRawAlterTableRule().check(context);

        assertEquals(1, violations.size());
        assertTrue(violations.getFirst().message().contains("ddl_utils.add_column"),
                violations.getFirst().message());
        assertFalse(violations.getFirst().message().contains("add_foreign_key"),
                violations.getFirst().message());
    }

    /**
     * Every {@code ALTER TABLE} in an unsplit source is reported, not only the
     * first phrase in the blob.
     */
    @Test
    void reportsEveryAlterTableInAnUnsplitSource() {
        RuleContext context = RuleTestSupport.context(
                RuleTestSupport.changeSet(true, false, null, false),
                RuleTestSupport.unit("ALTER TABLE a ADD COLUMN c int;\n"
                        + "ALTER TABLE b ALTER COLUMN d DROP NOT NULL;", true, ""));

        List<Rule.Violation> violations = new BlockRawAlterTableRule().check(context);

        assertEquals(2, violations.size());
        assertTrue(violations.get(0).message().contains("on a"), violations.get(0).message());
        assertTrue(violations.get(0).message().contains("ddl_utils.add_column"), violations.get(0).message());
        assertTrue(violations.get(1).message().contains("on b"), violations.get(1).message());
        assertTrue(violations.get(1).message().contains("ddl_utils.drop_not_null"), violations.get(1).message());
    }

    /**
     * RENAME is unreserved in PostgreSQL, so an object named {@code rename} must
     * fall through to the clause that actually follows it.
     */
    @Test
    void doesNotClaimRenameWhenRenameIsAnIdentifier() {
        assertTrue(check("ALTER TABLE t ADD CONSTRAINT rename UNIQUE (a);")
                .getFirst().message().contains("ddl_utils.add_unique_constraint_using_index"));
        assertTrue(check("ALTER TABLE t ADD COLUMN rename text;")
                .getFirst().message().contains("ddl_utils.add_column"));
        assertTrue(check("ALTER TABLE t RENAME old TO new;")
                .getFirst().message().contains("ddl_utils.rename_column"));
    }

    /**
     * Every {@code ALTER TABLE} in a multi-statement changeset is reported, and
     * a raw rollback {@code ALTER TABLE} is reported too.
     */
    @Test
    void reportsEachStatementAndRollback() {
        assertEquals(2, check("ALTER TABLE t ADD COLUMN a int; ALTER TABLE t ADD COLUMN b int;").size());

        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(), true, List.of());
        RuleContext context = new RuleContext(changeSet, List.of(),
                List.of(RuleTestSupport.unit(SqlSource.Kind.INLINE_SQL, "ALTER TABLE t DROP COLUMN c;")));
        assertEquals(1, new BlockRawAlterTableRule().check(context).size());
    }

    /**
     * The rule is an error by default and reports through the engine.
     */
    @Test
    void isAnErrorByDefault() throws Exception {
        assertEquals(Severity.ERROR, new BlockRawAlterTableRule().defaultSeverity());

        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false, null, null, null,
                List.of(new SqlSource(SqlSource.Kind.INLINE_SQL, null, "ALTER TABLE t ADD COLUMN c int;", true, ";", true, null)),
                true, List.of());
        List<Finding> findings = Linter.withRules(List.of(new BlockRawAlterTableRule())).lint(List.of(changeSet));

        assertEquals(1, findings.size());
        assertEquals(BlockRawAlterTableRule.ID, findings.getFirst().ruleId());
        assertEquals(Severity.ERROR, findings.getFirst().severity());
    }
}
