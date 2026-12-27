package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.*;
import io.github.eyupmiduck.changelogvalidator.linter.config.LinterConfig;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.model.ChangeSet;
import io.github.eyupmiduck.changelogvalidator.linter.model.SqlSource;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatementSplitter;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link RequireConcurrentIndexCreationRule}: a plain
 * {@code CREATE [UNIQUE] INDEX} is reported (forward or rollback),
 * {@code CONCURRENTLY} and an index on a table created in the same changeset are
 * accepted, and the rule is opt-in.
 */
class RequireConcurrentIndexCreationRuleTest {

    private static final Path FILE = RuleTestSupport.FILE;


    private static ChangeSet changeSet(String sql) {
        return new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false, null, null, null,
                List.of(new SqlSource(SqlSource.Kind.INLINE_SQL, null, sql, true, ";", true, null)),
                false, List.of());
    }

    /**
     * A plain {@code CREATE INDEX} is reported with the table and the statement's
     * location.
     */
    @Test
    void reportsPlainCreateIndex() {
        List<Rule.Violation> violations = new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE INDEX idx ON t (c);"));

        assertEquals(1, violations.size());
        Rule.Violation violation = violations.getFirst();
        assertEquals("CREATE INDEX", violation.statement());
        assertTrue(violation.message().contains("blocks writes on t"));
        assertEquals(FILE, violation.file());
        assertEquals(1, violation.line());
        assertEquals(1, violation.column());
    }

    /**
     * {@code CREATE INDEX CONCURRENTLY}, a {@code UNIQUE} concurrency build, and
     * {@code ONLY} are accepted; other commands are ignored.
     */
    @Test
    void acceptsConcurrentAndIgnoresOtherStatements() {
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE INDEX CONCURRENTLY idx ON t (c);")).isEmpty());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE UNIQUE INDEX CONCURRENTLY idx ON t (c);")).isEmpty());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("DROP INDEX idx;")).isEmpty());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE t (c int);")).isEmpty());
    }

    /**
     * A plain {@code CREATE UNIQUE INDEX} and {@code CREATE INDEX ... ON ONLY}
     * are reported.
     */
    @Test
    void reportsUniqueAndOnly() {
        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE UNIQUE INDEX idx ON t (c);")).size());
        List<Rule.Violation> only = new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE INDEX idx ON ONLY t (c);"));
        assertEquals(1, only.size());
        assertTrue(only.getFirst().message().contains("blocks writes on t"));
    }

    /**
     * An index on a table created in the same changeset is accepted, including a
     * schema-qualified one; an unrelated created table does not exempt it.
     */
    @Test
    void exemptsTablesCreatedInTheSameChangeset() {
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE t (c int); CREATE INDEX idx ON t (c);")).isEmpty());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE public.t (c int); CREATE INDEX idx ON public.t (c);")).isEmpty());
        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE UNLOGGED TABLE IF NOT EXISTS t (c int); CREATE INDEX idx ON t (c);")).size());
        // A qualified CREATE TABLE and an unqualified index (and the reverse) name
        // the same table, so the fresh-schema exemption applies.
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE public.t (c int); CREATE INDEX idx ON t (c);")).isEmpty());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE t (c int); CREATE INDEX idx ON public.t (c);")).isEmpty());

        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE other (c int); CREATE INDEX idx ON t (c);")).size());
    }

    /**
     * ADD UNIQUE and ADD PRIMARY KEY build an index unless USING INDEX is given,
     * and IF NOT EXISTS does not make the table fresh.
     */
    @Test
    void reportsAddUniqueAndPrimaryKeyIndexBuilds() {
        List<Rule.Violation> unique = new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("ALTER TABLE t ADD UNIQUE (c);"));
        assertEquals(1, unique.size());
        assertEquals("ALTER TABLE ... ADD UNIQUE", unique.getFirst().statement());
        assertTrue(unique.getFirst().message().contains("t"), unique.getFirst().message());

        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("ALTER TABLE t ADD CONSTRAINT uq UNIQUE (c);")).size());
        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("ALTER TABLE t ADD PRIMARY KEY (c);")).size());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("ALTER TABLE t ADD CONSTRAINT pk PRIMARY KEY USING INDEX idx;"))
                .isEmpty());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("ALTER TABLE t ADD COLUMN c int;")).isEmpty());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE t (c int); ALTER TABLE t ADD UNIQUE (c);")).isEmpty());
        assertEquals(2, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("ALTER TABLE t ADD UNIQUE (c), ADD PRIMARY KEY (d);")).size());
        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE IF NOT EXISTS t (c int);"
                        + " ALTER TABLE t ADD UNIQUE (c);")).size());
    }

    /**
     * Column-level UNIQUE and PRIMARY KEY constraints on ADD COLUMN build a
     * blocking index just like table-level constraints.
     */
    @Test
    void reportsColumnConstraintUniqueAndPrimaryKey() {
        List<Rule.Violation> unique = new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("ALTER TABLE t ADD COLUMN c int UNIQUE;"));
        assertEquals(1, unique.size());
        assertEquals("ALTER TABLE ... ADD UNIQUE", unique.getFirst().statement());

        List<Rule.Violation> primary = new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("ALTER TABLE t ADD COLUMN c int PRIMARY KEY;"));
        assertEquals(1, primary.size());
        assertEquals("ALTER TABLE ... ADD PRIMARY KEY", primary.getFirst().statement());
    }

    /**
     * USING INDEX only avoids the blocking build when it names a pre-built
     * index; USING INDEX TABLESPACE builds a new one.
     */
    @Test
    void acceptsUsingIndexOnlyWhenItNamesAnIndex() {
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context(
                        "ALTER TABLE t ADD CONSTRAINT uq UNIQUE (c) USING INDEX idx;"))
                .isEmpty());
        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context(
                        "ALTER TABLE t ADD CONSTRAINT uq UNIQUE (c) USING INDEX TABLESPACE fast;"))
                .size());
        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context(
                        "ALTER TABLE t ADD CONSTRAINT pk PRIMARY KEY (c) USING INDEX TABLESPACE fast;"))
                .size());
    }

    /**
     * Identifiers are compared after normalisation, so an unquoted reference does
     * not match a quoted one of a different case.
     */
    @Test
    void comparesNormalisedIdentifiers() {
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE \"T\" (c int); CREATE INDEX idx ON \"T\" (c);")).isEmpty());

        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE T (c int); CREATE INDEX idx ON \"T\" (c);")).size());
    }

    /**
     * A plain {@code CREATE INDEX} inside an anonymous {@code DO} block is
     * reported, while the concurrent form is accepted.
     */
    @Test
    void reportsIndexesInsideDoBlocks() {
        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("DO $$ BEGIN CREATE INDEX idx ON t (c); END $$;")).size());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("DO $$ BEGIN CREATE INDEX CONCURRENTLY idx ON t (c); END $$;"))
                .isEmpty());
    }

    /**
     * A plain {@code CREATE INDEX} in rollback SQL is reported too.
     */
    @Test
    void checksRollback() {
        List<Rule.Violation> violations = new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context(null, "CREATE INDEX idx ON t (c);"));

        assertEquals(1, violations.size());
    }

    /**
     * A source scoped to another database is not checked on the PostgreSQL
     * target.
     */
    @Test
    void ignoresSourcesForAnotherDatabase() {
        RuleContext context = RuleTestSupport.context(
                RuleTestSupport.changeSet(true, false, null, false),
                RuleTestSupport.unit("CREATE INDEX idx ON t (c);", "oracle"));

        assertTrue(new RequireConcurrentIndexCreationRule().check(context).isEmpty());
    }

    /**
     * A trailing {@code CREATE INDEX} in an unsplit block is still detected, and
     * a table created in the other direction does not exempt an index because
     * the directions never run together.
     */
    @Test
    void detectsIndexesInAnUnsplitBlockAndDoesNotExemptAcrossDirections() {
        String sql = "CREATE TABLE other (c int); CREATE INDEX idx ON t (c);";
        SqlUnit unsplit = new SqlUnit(new SqlSource(SqlSource.Kind.INLINE_SQL, null, sql, true, ";", true, null),
                FILE, sql, SqlLexer.tokenize(sql), SqlStatementSplitter.split(sql, false, ";", true));
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(), false, List.of());

        List<Rule.Violation> violations = new RequireConcurrentIndexCreationRule()
                .check(new RuleContext(changeSet, List.of(unsplit), List.of()));

        assertEquals(1, violations.size());
        assertTrue(violations.getFirst().message().contains("blocks writes on t"));

        assertEquals(1, new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE t (c int);", "CREATE INDEX idx ON t (c);")).size());
        assertTrue(new RequireConcurrentIndexCreationRule()
                .check(RuleTestSupport.context("CREATE TABLE t (c int);", "CREATE TABLE t (c int); CREATE INDEX idx ON t (c);"))
                .isEmpty());
    }

    /**
     * The rule is opt-in, warns by default, and reports through the engine when
     * included.
     */
    @Test
    void isOptInAndWarns() throws Exception {
        assertEquals(Severity.WARNING, new RequireConcurrentIndexCreationRule().defaultSeverity());
        assertTrue(Linter.withRules(List.of(new RequireConcurrentIndexCreationRule()))
                .lint(List.of(changeSet("CREATE INDEX idx ON t (c);"))).isEmpty());

        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(),
                List.of(RequireConcurrentIndexCreationRule.ID), Map.of());
        List<Finding> findings = new Linter(List.of(new RequireConcurrentIndexCreationRule()), config)
                .lint(List.of(changeSet("CREATE INDEX idx ON t (c);")));

        assertEquals(1, findings.size());
        assertEquals(RequireConcurrentIndexCreationRule.ID, findings.getFirst().ruleId());
        assertEquals(Severity.WARNING, findings.getFirst().severity());
    }
}
