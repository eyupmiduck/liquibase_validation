package io.github.eyupmiduck.changelogvalidator.linter;

import io.github.eyupmiduck.changelogvalidator.linter.config.LinterConfig;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link Linter}: it evaluates rules over inline and file SQL, adds the
 * rule id, severity and changeset context, honors configuration exclusions and
 * severity overrides, supports opt-in rules, rejects unknown rule ids, and
 * applies the {@code failOn} threshold.
 */
class LinterTest {

    private static final String RULE_ID = "test-forbidden-word";

    @TempDir
    Path tempDir;

    private static Finding findingWith(Severity severity) {
        return new Finding(RULE_ID, severity, "cs-1", "me", Path.of("/changelog.xml"), 1, 1, "m", null);
    }

    private static ChangeSet inlineChangeSet(String sql) {
        return new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false, null, null, null,
                List.of(new SqlSource(SqlSource.Kind.INLINE_SQL, null, sql, true, ";", true, null)),
                false, List.of());
    }

    /**
     * A rule violation carries the rule id, severity, changeset context and the
     * location of the offending token.
     */
    @Test
    void reportsFindingsWithContext() throws IOException {
        Linter linter = Linter.withRules(List.of(new ForbiddenWordRule()));

        List<Finding> findings = linter.lint(List.of(inlineChangeSet("SELECT bad")));

        assertEquals(1, findings.size());
        Finding finding = findings.getFirst();
        assertEquals(RULE_ID, finding.ruleId());
        assertEquals(Severity.WARNING, finding.severity());
        assertEquals("cs-1", finding.changeSetId());
        assertEquals("me", finding.changeSetAuthor());
        assertEquals(Path.of("/changelog.xml"), finding.file());
        assertEquals(1, finding.line());
        assertEquals(8, finding.column());
        assertEquals("uses the forbidden word", finding.message());
        assertEquals("remove it", finding.help());
    }

    /**
     * An inline source's token line is shifted to the declaring XML element, so a
     * finding does not point at line 1 of the changelog.
     */
    @Test
    void usesTheDeclaredLineForInlineSql() throws IOException {
        SqlSource source = new SqlSource(SqlSource.Kind.INLINE_SQL, null, "SELECT bad", true, ";", true, null, 7);
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(source), false, List.of());

        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule())).lint(List.of(changeSet));

        assertEquals(1, findings.size());
        assertEquals(7, findings.getFirst().line());
        assertEquals(8, findings.getFirst().column());
    }

    /**
     * A {@code <comment>} child of {@code <sql>} is not part of the SQL, so a
     * comment with an apostrophe or leading text does not hide the statement's
     * findings.
     */
    @Test
    void lintsSqlWithACommentChild() throws IOException {
        Path master = tempDir.resolve("master.xml");
        Files.writeString(master, """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                    <changeSet id="001-a" author="a" dbms="postgresql">
                        <sql><comment>Build the index online</comment>
                            CREATE INDEX CONCURRENTLY i ON t (c);</sql>
                        <rollback/>
                    </changeSet>
                    <changeSet id="002-b" author="a" dbms="postgresql">
                        <sql><comment>Don't block writes</comment>
                            ALTER TABLE big ADD COLUMN c int;</sql>
                        <rollback/>
                    </changeSet>
                </databaseChangeLog>
                """);

        ChangelogProject project = ChangelogModel.project(tempDir, master);
        List<Finding> findings = Linter.withRules(
                io.github.eyupmiduck.changelogvalidator.linter.rules.Rules.all((Integer) null)).lint(project);

        List<String> ids = findings.stream().map(Finding::ruleId).toList();
        assertTrue(ids.contains("changeset-run-in-transaction-required"), ids.toString());
        assertTrue(ids.contains("block-raw-alter-table"), ids.toString());
    }

    /**
     * Inline SQL starting on the same line as its {@code <sql>} element reports
     * the XML column, not column 1 relative to the SQL text.
     */
    @Test
    void reportsInlineSqlColumnInTheXmlLine() throws IOException {
        Path master = tempDir.resolve("inline-column.xml");
        String line = "<databaseChangeLog xmlns=\"http://www.liquibase.org/xml/ns/dbchangelog\">"
                + "<changeSet id=\"001\" author=\"a\"><sql>SELECT bad;</sql><rollback/>"
                + "</changeSet></databaseChangeLog>";
        Files.writeString(master, "<?xml version=\"1.0\"?>\n" + line);
        ChangelogProject project = ChangelogModel.project(tempDir, master);

        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule())).lint(project);

        assertEquals(1, findings.size(), findings.toString());
        assertEquals(2, findings.getFirst().line());
        assertEquals(line.indexOf("bad") + 1, findings.getFirst().column());
    }

    /**
     * A formatted SQL changelog is parsed through {@code <include>} and a finding
     * points at the SQL line in the {@code .sql} file.
     */
    @Test
    void lintsAFormattedSqlChangelogAtTheFileLine() throws IOException {
        Path changelog = tempDir.resolve("db.changelog.sql");
        Files.writeString(changelog, """
                --liquibase formatted sql
                --changeset me:1
                SELECT bad;
                """);
        Path master = tempDir.resolve("master.xml");
        Files.writeString(master, """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                    <include file="db.changelog.sql" relativeToChangelogFile="true"/>
                </databaseChangeLog>
                """);

        ChangelogProject project = ChangelogModel.project(tempDir, master);
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule())).lint(project);

        assertEquals(1, findings.size());
        assertEquals(changelog, findings.getFirst().file());
        assertEquals(3, findings.getFirst().line());
    }

    /**
     * A CRLF SQL file reports findings on the same line and column as its LF
     * equivalent.
     */
    @Test
    void reportsLinesAndColumnsForCrlfFiles() throws IOException {
        Path sqlFile = tempDir.resolve("crlf.sql");
        Files.writeString(sqlFile, "SELECT 1\r\nFROM t\r\nWHERE bad = 1\r\n");
        ChangeSet changeSet = new ChangeSet("cs-crlf", "me", tempDir.resolve("changelog.xml"), true, false,
                null, null, null,
                List.of(new SqlSource(SqlSource.Kind.SQL_FILE, sqlFile, null, true, ";", true, null)),
                false, List.of());

        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule())).lint(List.of(changeSet));

        assertEquals(1, findings.size());
        assertEquals(3, findings.getFirst().line());
        assertEquals(7, findings.getFirst().column());
    }

    /**
     * An absent endDelimiter splits on a line containing only / (or GO), so two
     * concurrent index statements separated by / are counted as two statements.
     */
    @Test
    void lintsAbsentDefaultDelimiterLikeLiquibase() throws IOException {
        Path master = tempDir.resolve("delimiter-master.xml");
        Files.writeString(master, """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                    <changeSet id="001-x" author="a" runInTransaction="false" dbms="postgresql">
                        <sql>CREATE INDEX CONCURRENTLY i_a ON t (a)
                /
                CREATE INDEX CONCURRENTLY i_b ON t (b)</sql>
                        <rollback/>
                    </changeSet>
                </databaseChangeLog>
                """);

        ChangelogProject project = ChangelogModel.project(tempDir, master);
        List<Finding> findings = Linter.withRules(
                io.github.eyupmiduck.changelogvalidator.linter.rules.Rules.all((Integer) null)).lint(project);

        assertTrue(findings.stream().anyMatch(finding -> finding.ruleId().equals("changeset-single-statement")),
                findings.toString());
    }

    /**
     * A BEGIN ATOMIC sqlFile body is one command, so a non-transactional
     * changeset does not get a spurious multi-statement warning.
     */
    @Test
    void countsBeginAtomicSqlFileAsOneCommand() throws IOException {
        Path body = tempDir.resolve("fn.sql");
        Files.writeString(body, "CREATE FUNCTION app.f() RETURNS int LANGUAGE sql BEGIN ATOMIC"
                + " SELECT 1; SELECT 2; END;");
        Path master = tempDir.resolve("begin-atomic-master.xml");
        Files.writeString(master, """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                    <changeSet id="001-fn" author="a" runInTransaction="false" dbms="postgresql">
                        <sqlFile path="fn.sql" relativeToChangelogFile="true"/>
                        <rollback/>
                    </changeSet>
                </databaseChangeLog>
                """);
        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(),
                List.of("changeset-prefer-single-statement"), Map.of());
        Linter linter = new Linter(List.of(
                new io.github.eyupmiduck.changelogvalidator.linter.rules.PreferSingleStatementRule()), config);
        ChangelogProject project = ChangelogModel.project(tempDir, master);

        assertTrue(linter.lint(project).isEmpty());
    }

    /**
     * With a dollar-quote endDelimiter, statements after a delimiter line still
     * expose tokens to rules instead of sitting inside a phantom dollar string.
     */
    @Test
    void lintsStatementsDelimitedByADollarQuoteLine() throws IOException {
        SqlSource source = new SqlSource(SqlSource.Kind.INLINE_SQL, null,
                "SELECT 1\n$$\nSELECT bad\n$$\n", true, "$$", true, null);
        ChangeSet changeSet = new ChangeSet("cs-dollar", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(source), false, List.of());

        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule())).lint(List.of(changeSet));

        assertEquals(1, findings.size(), findings.toString());
        assertEquals(3, findings.getFirst().line());
        assertEquals(8, findings.getFirst().column());
    }

    /**
     * An unterminated string literal produces a built-in error finding instead
     * of silently hiding the rest of the source from the rules.
     */
    @Test
    void reportsLexerErrors() throws IOException {
        List<Finding> findings = Linter.withRules(
                        io.github.eyupmiduck.changelogvalidator.linter.rules.Rules.all((Integer) null))
                .lint(List.of(inlineChangeSet("SELECT 'x;\nALTER TABLE t ADD COLUMN c int;")));

        List<Finding> lexErrors = findings.stream()
                .filter(finding -> finding.ruleId().equals("sql-lex-error"))
                .toList();
        assertEquals(1, lexErrors.size(), findings.toString());
        assertEquals(Severity.ERROR, lexErrors.getFirst().severity());
        assertEquals(1, lexErrors.getFirst().line());
        assertEquals(8, lexErrors.getFirst().column());
    }

    /**
     * A UTF-8 BOM in a sqlFile is stripped before lexing, so start-anchored
     * classification still sees the first statement.
     */
    @Test
    void lintsAUtf8BomSqlFile() throws IOException {
        Path sqlFile = tempDir.resolve("bom.sql");
        Files.writeString(sqlFile, "\uFEFFREINDEX INDEX CONCURRENTLY idx;");
        ChangeSet changeSet = new ChangeSet("cs-bom", "me", tempDir.resolve("changelog.xml"), true, false,
                "postgresql", null, null,
                List.of(new SqlSource(SqlSource.Kind.SQL_FILE, sqlFile, null, true, null, true, null)),
                true, List.of());

        List<Finding> findings = Linter.withRules(
                io.github.eyupmiduck.changelogvalidator.linter.rules.Rules.all(17)).lint(List.of(changeSet));

        assertTrue(findings.stream().anyMatch(finding ->
                        finding.ruleId().equals("changeset-run-in-transaction-required")
                                && "REINDEX CONCURRENTLY".equals(finding.statement())),
                findings.toString());
    }

    /**
     * A file-based source is read and reported against the SQL file, and inline
     * self-closing sources are not read.
     */
    @Test
    void readsFileSources() throws IOException {
        Path sqlFile = tempDir.resolve("bad.sql");
        Files.writeString(sqlFile, "SELECT bad;");
        ChangeSet changeSet = new ChangeSet("cs-file", "me", tempDir.resolve("changelog.xml"), true, false,
                null, null, null,
                List.of(new SqlSource(SqlSource.Kind.SQL_FILE, sqlFile, null, true, ";", true, null)),
                false, List.of());

        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule())).lint(List.of(changeSet));

        assertEquals(1, findings.size());
        assertEquals(sqlFile, findings.getFirst().file());
    }

    /**
     * A rule listed under {@code exclude} does not run.
     */
    @Test
    void skipsExcludedRules() throws IOException {
        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(RULE_ID), List.of(), Map.of());
        Linter linter = new Linter(List.of(new ForbiddenWordRule()), config);

        assertTrue(linter.lint(List.of(inlineChangeSet("SELECT bad"))).isEmpty());
    }

    /**
     * A per-rule severity override replaces the rule's default.
     */
    @Test
    void appliesSeverityOverride() throws IOException {
        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(), List.of(),
                Map.of(RULE_ID, new LinterConfig.RuleSettings(Severity.ERROR, Map.of())));
        Linter linter = new Linter(List.of(new ForbiddenWordRule()), config);

        List<Finding> findings = linter.lint(List.of(inlineChangeSet("SELECT bad")));

        assertEquals(Severity.ERROR, findings.getFirst().severity());
    }

    /**
     * An opt-in rule runs only when the configuration includes it.
     */
    @Test
    void enablesOptInRules() throws IOException {
        Rule optIn = new OptInRule();
        assertTrue(Linter.withRules(List.of(optIn)).lint(List.of(inlineChangeSet("SELECT bad"))).isEmpty());

        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(), List.of(optIn.id()), Map.of());
        assertEquals(1, new Linter(List.of(optIn), config).lint(List.of(inlineChangeSet("SELECT bad"))).size());
    }

    /**
     * A configuration that references an unknown rule id is rejected.
     */
    @Test
    void rejectsUnknownRuleIds() {
        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of("no-such-rule"), List.of(), Map.of());

        assertThrows(IllegalArgumentException.class, () -> new Linter(List.of(new ForbiddenWordRule()), config));
    }

    /**
     * Registering two rules with the same id is rejected, so a rule cannot report
     * the same violation twice.
     */
    @Test
    void rejectsDuplicateRuleIds() {
        assertThrows(IllegalArgumentException.class,
                () -> Linter.withRules(List.of(new ForbiddenWordRule(), new ForbiddenWordRule())));
    }

    /**
     * The {@code failOn} threshold decides whether findings fail the run.
     */
    @Test
    void appliesFailOnThreshold() throws IOException {
        Linter linter = Linter.withRules(List.of(new ForbiddenWordRule()));

        assertFalse(linter.fails(List.of()));
        assertFalse(linter.fails(List.of(findingWith(Severity.INFO))));
        assertTrue(linter.fails(List.of(findingWith(Severity.ERROR))));
    }

    /**
     * A null threshold ({@code failOn: none}) never fails, even for errors.
     */
    @Test
    void neverFailsWithoutAFailureThreshold() {
        LinterConfig config = new LinterConfig(null, null, List.of(), List.of(), Map.of());
        Linter linter = new Linter(List.of(new ForbiddenWordRule()), config);

        assertFalse(linter.fails(List.of(findingWith(Severity.ERROR))));
    }

    /**
     * An inline suppression with a reason hides the finding for the changeset.
     */
    @Test
    void suppressesFindingsWithAnInlineComment() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        -- liquibase-linter:ignore test-forbidden-word reason=accepted for this test
                        SELECT bad""")));

        assertTrue(findings.isEmpty(), findings.toString());
    }

    /**
     * A suppression naming another known rule does not hide this rule's finding.
     */
    @Test
    void suppressesOnlyTheNamedRule() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule(), new OptInRule()))
                .lint(List.of(inlineChangeSet("""
                        -- liquibase-linter:ignore test-opt-in reason=accepted
                        SELECT bad""")));

        assertEquals(2, findings.size(), findings.toString());
        assertEquals(RULE_ID, findings.getFirst().ruleId());
        assertEquals("unused-inline-suppression", findings.get(1).ruleId());
    }

    /**
     * A suppression without a reason fails closed instead of hiding a finding.
     */
    @Test
    void rejectsASuppressionWithoutAReason() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> Linter.withRules(List.of(new ForbiddenWordRule()))
                        .lint(List.of(inlineChangeSet("""
                                -- liquibase-linter:ignore
                                SELECT bad"""))));

        assertTrue(failure.getMessage().contains("reason"), failure.getMessage());
    }

    /**
     * A suppression naming an unknown rule fails closed, so a typo cannot look
     * like a working suppression.
     */
    @Test
    void rejectsAnUnknownRuleInASuppression() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> Linter.withRules(List.of(new ForbiddenWordRule()))
                        .lint(List.of(inlineChangeSet("""
                                -- liquibase-linter:ignore no-such-rule reason=typo
                                SELECT bad"""))));

        assertTrue(failure.getMessage().contains("unknown rule id"), failure.getMessage());
    }

    /**
     * A suppression must start its line: the same marker after SQL code on the
     * same line is an ordinary trailing comment and does not suppress.
     */
    @Test
    void ignoresASuppressionMarkerAfterSqlOnTheSameLine() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        SELECT bad -- liquibase-linter:ignore reason=oops""")));

        assertEquals(1, findings.size(), findings.toString());
        assertEquals(RULE_ID, findings.getFirst().ruleId());
    }

    /**
     * A form feed is a vertical separator, not horizontal whitespace, so a
     * suppression after SQL code separated by one does not start its line.
     */
    @Test
    void doesNotTreatFormFeedAsHorizontalWhitespace() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        SELECT bad\f-- liquibase-linter:ignore reason=oops""")));

        assertEquals(1, findings.size(), findings.toString());
    }

    /**
     * A suppression indented with horizontal whitespace still starts its line.
     */
    @Test
    void acceptsAnIndentedSuppression() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        \t-- liquibase-linter:ignore test-forbidden-word reason=accepted
                        SELECT bad""")));

        assertTrue(findings.isEmpty(), findings.toString());
    }

    /**
     * A rules part made only of separators names no rule, so it fails closed like
     * an unknown rule id instead of suppressing nothing silently.
     */
    @Test
    void rejectsASuppressionThatNamesNoRule() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> Linter.withRules(List.of(new ForbiddenWordRule()))
                        .lint(List.of(inlineChangeSet("""
                                -- liquibase-linter:ignore , , reason=oops
                                SELECT bad"""))));

        assertTrue(failure.getMessage().contains("names no rule ids"), failure.getMessage());
    }

    /**
     * The case-insensitive search returns an index into the original text even
     * when lowercasing would change the string's length.
     */
    @Test
    void indexOfIgnoreCaseKeepsTheOriginalOffsets() {
        assertEquals(3, Linter.indexOfIgnoreCase("İİxreason=", "reason="));
        assertEquals(-1, Linter.indexOfIgnoreCase("no marker", "reason="));
    }

    /**
     * A suppression inside a routine body is found by re-lexing the body.
     */
    @Test
    void suppressesFindingsInsideARoutineBody() throws IOException {
        SqlSource source = new SqlSource(SqlSource.Kind.ROUTINE_BODY, null, """
                CREATE FUNCTION f() RETURNS void AS $$
                -- liquibase-linter:ignore test-forbidden-word reason=accepted in the body
                BEGIN
                    PERFORM bad;
                END;
                $$ LANGUAGE plpgsql;
                """, false, ";", true, null);
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(source), false, List.of());

        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule())).lint(List.of(changeSet));

        assertTrue(findings.isEmpty(), findings.toString());
    }

    /**
     * Blanket suppressions and rule ids after reason= are rejected.
     */
    @Test
    void rejectsBlanketSuppressionsAndIdsAfterReason() {
        assertThrows(IllegalArgumentException.class, () -> Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        -- liquibase-linter:ignore * reason=oops
                        SELECT bad"""))));
        assertThrows(IllegalArgumentException.class, () -> Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        -- liquibase-linter:ignore reason=oops
                        SELECT bad"""))));
        IllegalArgumentException afterReason = assertThrows(IllegalArgumentException.class,
                () -> Linter.withRules(List.of(new ForbiddenWordRule()))
                        .lint(List.of(inlineChangeSet("""
                                -- liquibase-linter:ignore reason=oops test-forbidden-word
                                SELECT bad"""))));
        assertTrue(afterReason.getMessage().contains("before reason"), afterReason.getMessage());
    }

    /**
     * The no-space directive form is accepted when it names an explicit rule.
     */
    @Test
    void acceptsTheNoSpaceSuppressionForm() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        --liquibase-linter:ignore test-forbidden-word reason=accepted
                        SELECT bad""")));

        assertTrue(findings.isEmpty(), findings.toString());
    }

    /**
     * A rollback-only suppression does not hide a forward finding.
     */
    @Test
    void rollbackSuppressionDoesNotHideAForwardFinding() throws IOException {
        SqlSource forward = new SqlSource(SqlSource.Kind.INLINE_SQL, null, "SELECT bad",
                true, ";", true, null, 1);
        SqlSource rollback = new SqlSource(SqlSource.Kind.INLINE_SQL, null,
                "-- liquibase-linter:ignore test-forbidden-word reason=rollback only\nSELECT 1",
                true, ";", true, null, 1);
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(forward), true, List.of(rollback));

        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule())).lint(List.of(changeSet));

        assertTrue(findings.stream().anyMatch(finding -> finding.ruleId().equals(RULE_ID)),
                findings.toString());
    }

    /**
     * An unused named suppression is reported as a stale error.
     */
    @Test
    void reportsUnusedSuppressionsAsStale() throws IOException {
        Linter linter = Linter.withRules(List.of(new ForbiddenWordRule()));
        List<Finding> findings = linter.lint(List.of(inlineChangeSet("""
                -- liquibase-linter:ignore test-forbidden-word reason=not needed
                SELECT 1""")));

        assertEquals(1, findings.size(), findings.toString());
        assertEquals("unused-inline-suppression", findings.getFirst().ruleId());
        assertEquals(Severity.ERROR, findings.getFirst().severity());
        assertTrue(findings.getFirst().message().contains("stale"), findings.toString());
        assertTrue(linter.fails(findings));
    }

    /**
     * A suppression applies only to the statement it precedes, not a later
     * statement in the same direction.
     */
    @Test
    void scopesSuppressionToTheFollowingStatement() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        -- liquibase-linter:ignore test-forbidden-word reason=first only
                        SELECT 1;
                        SELECT bad""")));

        assertTrue(findings.stream().anyMatch(finding -> finding.ruleId().equals(RULE_ID)),
                findings.toString());
        assertTrue(findings.stream().anyMatch(finding -> finding.ruleId().equals("unused-inline-suppression")),
                findings.toString());
    }

    /**
     * A violation present in both forward-only and rollback-only contexts is
     * direction-ambiguous and therefore cannot be hidden by a one-direction
     * suppression.
     */
    @Test
    void ambiguousDirectionIsNotSuppressedByOneDirection() throws IOException {
        SqlSource forward = new SqlSource(SqlSource.Kind.INLINE_SQL, null,
                "-- liquibase-linter:ignore test-forbidden-word reason=forward only\nSELECT bad",
                true, ";", true, null, 1);
        SqlSource rollback = new SqlSource(SqlSource.Kind.INLINE_SQL, null,
                "-- liquibase-linter:ignore test-forbidden-word reason=forward only\nSELECT bad",
                true, ";", true, null, 1);
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(forward), true, List.of(rollback));

        List<Finding> findings = Linter.withRules(List.of(new BothDirectionsForbiddenWordRule()))
                .lint(List.of(changeSet));

        assertTrue(findings.stream().anyMatch(finding -> finding.ruleId().equals(RULE_ID)),
                findings.toString());
    }

    /**
     * A project-rule violation at the changeset line is suppressed by an inline
     * suppression naming that rule inside the changeset (changeset-wide scope).
     */
    @Test
    void suppressesProjectRuleByNameAcrossChangesetScope() throws IOException {
        ChangeSet changeSet = inlineChangeSet("""
                -- liquibase-linter:ignore test-project-rule reason=accepted
                SELECT 1""");
        ProjectRule projectRule = new ProjectRule() {
            @Override
            public String id() {
                return "test-project-rule";
            }

            @Override
            public Severity defaultSeverity() {
                return Severity.ERROR;
            }

            @Override
            public String description() {
                return "test project rule";
            }

            @Override
            public String help() {
                return "none";
            }

            @Override
            public List<Violation> check(List<ChangeSet> changeSets) {
                return List.of(new Violation(changeSets.getFirst(), null, "project violation", null));
            }
        };
        Linter linter = new Linter(List.of(), List.of(projectRule), LinterConfig.defaults());

        List<Finding> findings = linter.lint(List.of(changeSet));

        assertTrue(findings.isEmpty(), findings.toString());
    }

    /**
     * One suppression comment in an inline SQL-standard body is collected once,
     * not once per overlapping token slice.
     */
    @Test
    void countsOneSuppressionInsideAnInlineAtomicBody() throws IOException {
        SqlSource source = new SqlSource(SqlSource.Kind.INLINE_SQL, null,
                "CREATE FUNCTION f() RETURNS int LANGUAGE sql BEGIN ATOMIC SELECT 1; END;\n"
                        + "-- liquibase-linter:ignore test-forbidden-word reason=not needed",
                false, ";", true, null, 1);
        ChangeSet changeSet = new ChangeSet("cs-1", "me", Path.of("/changelog.xml"), true, false,
                null, null, null, List.of(source), false, List.of());

        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule())).lint(List.of(changeSet));

        assertEquals(1, findings.stream().filter(f -> f.ruleId().equals("unused-inline-suppression")).count(),
                findings.toString());
    }

    /**
     * A suppression inside a BEGIN ATOMIC routine body is collected once even
     * though both the unit tokens and the extracted body tokens contain it.
     */
    @Test
    void countsOneSuppressionInsideABeginAtomicBody() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        CREATE FUNCTION f() RETURNS int LANGUAGE sql BEGIN ATOMIC
                        SELECT 1;
                        -- liquibase-linter:ignore test-forbidden-word reason=inside body
                        SELECT 2;
                        END;""")));

        assertEquals(1, findings.stream()
                .filter(finding -> finding.ruleId().equals("unused-inline-suppression"))
                .count(), findings.toString());
    }

    /**
     * A suppression for the first statement on a line does not cover a later
     * statement on the same line.
     */
    @Test
    void scopesSuppressionByColumnWhenStatementsShareALine() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule()))
                .lint(List.of(inlineChangeSet("""
                        -- liquibase-linter:ignore test-forbidden-word reason=first only
                        SELECT 1; SELECT bad""")));

        assertTrue(findings.stream().anyMatch(finding -> finding.ruleId().equals(RULE_ID)),
                findings.toString());
        assertTrue(findings.stream().anyMatch(finding -> finding.ruleId().equals("unused-inline-suppression")),
                findings.toString());
    }

    /**
     * A multi-rule stale suppression reports its rule ids in insertion order.
     */
    @Test
    void reportsStaleSuppressionRuleIdsInInsertionOrder() throws IOException {
        List<Finding> findings = Linter.withRules(List.of(new ForbiddenWordRule(), new OptInRule()))
                .lint(List.of(inlineChangeSet("""
                        -- liquibase-linter:ignore test-opt-in,test-forbidden-word reason=not needed
                        SELECT 1""")));

        Finding stale = findings.stream()
                .filter(finding -> finding.ruleId().equals("unused-inline-suppression"))
                .findFirst()
                .orElseThrow();
        assertTrue(stale.message().contains("test-opt-in,test-forbidden-word"), stale.message());
    }

    /**
     * A rule that flags the word {@code bad} in forward SQL.
     */
    private static final class ForbiddenWordRule implements Rule {

        @Override
        public String id() {
            return RULE_ID;
        }

        @Override
        public Severity defaultSeverity() {
            return Severity.WARNING;
        }

        @Override
        public String description() {
            return "test rule for the word bad";
        }

        @Override
        public String help() {
            return "remove it";
        }

        @Override
        public List<Violation> check(RuleContext context) {
            List<Violation> violations = new ArrayList<>();
            for (RoutineBodies.Body body : RoutineBodies.find(context.forward())) {
                for (Token token : body.tokens()) {
                    if (token.matchesKeyword("bad")) {
                        violations.add(new Violation("uses the forbidden word", "remove it",
                                body.unit().file(), token.line(), token.column()));
                    }
                }
            }
            return violations;
        }
    }

    /**
     * Like {@link ForbiddenWordRule}, but scans both directions, so identical
     * forward and rollback SQL produces a direction-ambiguous violation.
     */
    private static final class BothDirectionsForbiddenWordRule implements Rule {
        @Override
        public String id() {
            return RULE_ID;
        }

        @Override
        public Severity defaultSeverity() {
            return Severity.WARNING;
        }

        @Override
        public String description() {
            return "test rule for the word bad in both directions";
        }

        @Override
        public String help() {
            return "remove it";
        }

        @Override
        public List<Violation> check(RuleContext context) {
            List<Violation> violations = new ArrayList<>();
            for (List<SqlUnit> units
                    : List.of(context.forward(), context.rollback())) {
                for (RoutineBodies.Body body : RoutineBodies.find(units)) {
                    for (Token token : body.tokens()) {
                        if (token.matchesKeyword("bad")) {
                            violations.add(new Violation("uses the forbidden word", "remove it",
                                    body.unit().file(), token.line(), token.column()));
                        }
                    }
                }
            }
            return violations;
        }
    }

    /**
     * A rule that is disabled unless included.
     */
    private static final class OptInRule implements Rule {

        @Override
        public String id() {
            return "test-opt-in";
        }

        @Override
        public Severity defaultSeverity() {
            return Severity.INFO;
        }

        @Override
        public boolean enabledByDefault() {
            return false;
        }

        @Override
        public String description() {
            return "test opt-in rule";
        }

        @Override
        public String help() {
            return "none";
        }

        @Override
        public List<Violation> check(RuleContext context) {
            return List.of(new Violation("opt-in", null, context.changeSet().changelogFile(), 1, 1));
        }
    }
}
