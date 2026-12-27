package io.github.eyupmiduck.changelogvalidator.linter.model;

import io.github.eyupmiduck.changelogvalidator.ChangelogTestSupport;
import io.github.eyupmiduck.changelogvalidator.linter.Finding;
import io.github.eyupmiduck.changelogvalidator.linter.Linter;
import io.github.eyupmiduck.changelogvalidator.linter.Severity;
import io.github.eyupmiduck.changelogvalidator.linter.config.LinterConfig;
import io.github.eyupmiduck.changelogvalidator.linter.rules.RequireConcurrentIndexCreationRule;
import io.github.eyupmiduck.changelogvalidator.linter.rules.Rules;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the normalisation the {@link ChangelogModel} captures: changelog
 * properties (first value wins), a changeset's {@code <modifySql>}
 * transformations, the SQL rendering of structured change types, and that the
 * {@link Linter} rules see the normalised SQL.
 */
class ChangelogModelNormalisationTest {

    @TempDir
    Path changelogRoot;

    private Path master;


    @BeforeEach
    void createChangelog() throws IOException {
        write("db.changelog-master.xml", ChangelogTestSupport.changelog("""
                <include file="changes.xml" relativeToChangelogFile="true"/>
                """));
        write("changes.xml", ChangelogTestSupport.changelog("""
                <property name="table_name" value="t"/>
                <property name="table_name" value="ignored"/>
                <property name="idx_name" value="idx_t"/>
                <changeSet id="010-create-index" author="a" runInTransaction="false">
                    <createIndex indexName="${idx_name}" tableName="${table_name}">
                        <column name="c"/>
                    </createIndex>
                </changeSet>
                <changeSet id="011-modify" author="a">
                    <sql>SELECT 1;</sql>
                    <modifySql applyToRollback="true" dbms="postgresql">
                        <append value=" --appended"/>
                        <replace replace="SELECT" with="SELECT DISTINCT"/>
                    </modifySql>
                </changeSet>
                <changeSet id="012-fresh-schema" author="a" runInTransaction="false">
                    <createTable tableName="fresh">
                        <column name="c" type="int"/>
                    </createTable>
                    <createIndex indexName="idx_fresh" tableName="fresh">
                        <column name="c"/>
                    </createIndex>
                </changeSet>
                <changeSet id="013-drop-index" author="a">
                    <dropIndex indexName="idx_t"/>
                </changeSet>
                """));
        master = changelogRoot.resolve("db.changelog-master.xml");
    }

    /**
     * Changelog properties are collected with Liquibase's first-value-wins rule
     * and attached to every changeset.
     */
    @Test
    void readsPropertiesFirstValueWins() throws IOException {
        ChangeSet modify = ChangelogTestSupport.byId(ChangelogModel.changesets(changelogRoot, master), "011-modify");

        assertEquals("t", modify.normalisation().properties().get("table_name"));
        assertEquals("idx_t", modify.normalisation().properties().get("idx_name"));
        assertEquals(Map.of("table_name", "t", "idx_name", "idx_t"), modify.normalisation().properties());
    }

    /**
     * A {@code <modifySql>} element is parsed into its transformations, carrying
     * the rollback and dbms attributes.
     */
    @Test
    void parsesModifySql() throws IOException {
        ChangeSet modify = ChangelogTestSupport.byId(ChangelogModel.changesets(changelogRoot, master), "011-modify");

        List<SqlModification> modifications = modify.normalisation().modifySql();
        assertEquals(2, modifications.size());
        assertEquals(SqlModification.Kind.APPEND, modifications.get(0).kind());
        assertEquals(" --appended", modifications.get(0).value());
        assertEquals(SqlModification.Kind.REPLACE, modifications.get(1).kind());
        assertEquals("SELECT", modifications.get(1).value());
        assertEquals("SELECT DISTINCT", modifications.get(1).with());
        assertTrue(modifications.get(0).applyToRollback());
        assertEquals("postgresql", modifications.get(0).dbms());
    }

    /**
     * Structured {@code createTable}, {@code createIndex} and {@code dropIndex}
     * changes render SQL sources, while a changeset with only another structured
     * type still contributes none.
     */
    @Test
    void rendersStructuredChangeTypes() throws IOException {
        List<ChangeSet> changesets = ChangelogModel.changesets(changelogRoot, master);

        ChangeSet createIndex = ChangelogTestSupport.byId(changesets, "010-create-index");
        assertEquals(1, createIndex.sqlSources().size());
        assertTrue(createIndex.sqlSources().getFirst().isInline());
        assertEquals("CREATE INDEX ${idx_name} ON ${table_name} (c);", createIndex.sqlSources().getFirst().text());

        assertEquals(1, ChangelogTestSupport.byId(changesets, "013-drop-index").sqlSources().size());
        assertEquals("DROP INDEX idx_t;", ChangelogTestSupport.byId(changesets, "013-drop-index").sqlSources().getFirst().text());

        ChangeSet fresh = ChangelogTestSupport.byId(changesets, "012-fresh-schema");
        assertEquals(2, fresh.sqlSources().size());
        assertEquals("CREATE TABLE fresh (c int);", fresh.sqlSources().get(0).text());
        assertEquals("CREATE INDEX idx_fresh ON fresh (c);", fresh.sqlSources().get(1).text());
    }

    /**
     * The linter sees the normalised structured SQL: the property-substituted
     * {@code createIndex} is reported, while the index whose table the same
     * changeset creates is exempt.
     */
    @Test
    void rulesSeeNormalisedStructuredSql() throws IOException {
        List<ChangeSet> changesets = ChangelogModel.changesets(changelogRoot, master);
        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(),
                List.of(RequireConcurrentIndexCreationRule.ID), Map.of());
        Linter linter = new Linter(Rules.all(17), Rules.projectRules(), Rules.projectAnalysisRules(config), config);

        List<Finding> findings = linter.lint(changesets);

        assertEquals(1, findings.size(), () -> "unexpected findings: " + findings);
        assertEquals("010-create-index", findings.getFirst().changeSetId());
        assertTrue(findings.getFirst().message().contains("blocks writes on t"),
                () -> "expected the substituted table, got: " + findings.getFirst().message());
    }

    /**
     * A changeset's and SQL source's attribute values expand changelog
     * properties, so {@code dbms}, {@code runInTransaction}, {@code endDelimiter}
     * and {@code splitStatements} select the same path Liquibase runs.
     */
    @Test
    void expandsPropertiesInChangesetAndSourceAttributes() throws IOException {
        write("changes.xml", ChangelogTestSupport.changelog("""
                <property name="db" value="postgresql"/>
                <property name="nontx" value="false"/>
                <property name="on_change" value="true"/>
                <property name="delimiter" value="GO"/>
                <property name="split" value="false"/>
                <changeSet id="020-attrs" author="a" dbms="${db}" runInTransaction="${nontx}"
                           runOnChange="${on_change}">
                    <sql splitStatements="${split}" endDelimiter="${delimiter}" dbms="${db}">SELECT 1;</sql>
                </changeSet>
                """));

        ChangeSet changeSet = ChangelogTestSupport.byId(ChangelogModel.changesets(
                changelogRoot, changelogRoot.resolve("db.changelog-master.xml")), "020-attrs");
        SqlSource source = changeSet.sqlSources().getFirst();

        assertEquals("postgresql", changeSet.dbms());
        assertFalse(changeSet.runInTransaction());
        assertTrue(changeSet.runOnChange());
        assertFalse(source.splitStatements());
        assertEquals("GO", source.endDelimiter());
        assertEquals("postgresql", source.dbms());
    }

    /**
     * An unresolved placeholder in a changeset or source attribute fails closed
     * with a diagnostic instead of silently disabling rules.
     */
    @Test
    void rejectsUnresolvedPropertiesInChangesetAndSourceAttributes() throws IOException {
        for (String xml : List.of(
                """
                        <changeSet id="030" author="a" dbms="${missing}">
                            <sql>SELECT 1;</sql>
                        </changeSet>
                        """,
                """
                        <changeSet id="031" author="a" runInTransaction="${missing}">
                            <sql>SELECT 1;</sql>
                        </changeSet>
                        """,
                """
                        <changeSet id="032" author="a">
                            <sql splitStatements="${missing}">SELECT 1;</sql>
                        </changeSet>
                        """,
                """
                        <changeSet id="033" author="a">
                            <sql endDelimiter="${missing}">SELECT 1;</sql>
                        </changeSet>
                        """)) {
            write("changes.xml", ChangelogTestSupport.changelog(xml));

            IOException failure = assertThrows(IOException.class,
                    () -> ChangelogModel.changesets(changelogRoot, changelogRoot.resolve("db.changelog-master.xml")));
            assertTrue(failure.getMessage().contains("unresolved property placeholder"), failure.getMessage());
        }
    }

    /**
     * A changeset gated by {@code dbms="${db}"} and with
     * {@code runInTransaction="${nontx}"} still reaches the PostgreSQL rules.
     */
    @Test
    void rulesSeeExpandedChangesetAttributes() throws IOException {
        write("changes.xml", ChangelogTestSupport.changelog("""
                <property name="db" value="postgresql"/>
                <property name="nontx" value="false"/>
                <changeSet id="040-dbms" author="a" dbms="${db}">
                    <sql>CREATE INDEX i ON big (c); ALTER TABLE big ADD COLUMN d int;</sql>
                </changeSet>
                <changeSet id="041-tx" author="a" runInTransaction="${nontx}">
                    <sql>CREATE INDEX CONCURRENTLY i1 ON t (a); CREATE INDEX CONCURRENTLY i2 ON t (b);</sql>
                </changeSet>
                """));
        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(),
                List.of(RequireConcurrentIndexCreationRule.ID), Map.of());
        Linter linter = new Linter(Rules.all(17), Rules.projectRules(), Rules.projectAnalysisRules(config), config);

        List<Finding> findings = linter.lint(ChangelogModel.changesets(
                changelogRoot, changelogRoot.resolve("db.changelog-master.xml")));

        List<String> ids = findings.stream().map(Finding::ruleId).toList();
        assertTrue(ids.contains("block-raw-alter-table"), ids.toString());
        assertTrue(ids.contains("require-concurrent-index-creation"), ids.toString());
        assertTrue(findings.stream().anyMatch(finding -> finding.ruleId().equals("changeset-single-statement")
                && finding.changeSetId().equals("041-tx")), findings.toString());
    }

    /**
     * Properties follow Liquibase's depth-first parse order: a property in an
     * included file is seen before a later sibling and wins.
     */
    @Test
    void resolvesPropertiesInLiquibaseParseOrder() throws IOException {
        write("db.changelog-master.xml", ChangelogTestSupport.changelog("""
                <include file="a.xml" relativeToChangelogFile="true"/>
                <include file="b.xml" relativeToChangelogFile="true"/>
                """));
        write("a.xml", ChangelogTestSupport.changelog("""
                <include file="c.xml" relativeToChangelogFile="true"/>
                <changeSet id="001-a" author="a"><sql>SELECT ${x};</sql></changeSet>
                """));
        write("b.xml", ChangelogTestSupport.changelog("""
                <property name="x" value="from-b"/>
                <changeSet id="002-b" author="a"><sql>SELECT ${x};</sql></changeSet>
                """));
        write("c.xml", ChangelogTestSupport.changelog("""
                <property name="x" value="from-c"/>
                <changeSet id="003-c" author="a"><sql>SELECT ${x};</sql></changeSet>
                """));

        List<ChangeSet> changesets = ChangelogModel.changesets(
                changelogRoot, changelogRoot.resolve("db.changelog-master.xml"));

        assertEquals("from-c", ChangelogTestSupport.byId(changesets, "001-a").normalisation().properties().get("x"));
        assertEquals("from-c", ChangelogTestSupport.byId(changesets, "002-b").normalisation().properties().get("x"));
        assertEquals("from-c", ChangelogTestSupport.byId(changesets, "003-c").normalisation().properties().get("x"));
    }

    /**
     * A property defined after a changeset is not applied to that earlier
     * changeset, while a later changeset sees it.
     */
    @Test
    void doesNotApplyAPropertyDefinedAfterTheChangeSet() throws IOException {
        write("changes.xml", ChangelogTestSupport.changelog("""
                <changeSet id="001-before" author="a"><sql>SELECT ${x};</sql></changeSet>
                <property name="x" value="later"/>
                <changeSet id="002-after" author="a"><sql>SELECT ${x};</sql></changeSet>
                """));

        List<ChangeSet> changesets = ChangelogModel.changesets(
                changelogRoot, changelogRoot.resolve("db.changelog-master.xml"));

        assertNull(ChangelogTestSupport.byId(changesets, "001-before").normalisation().properties().get("x"));
        assertEquals("later", ChangelogTestSupport.byId(changesets, "002-after").normalisation().properties().get("x"));
    }

    /**
     * A local property is visible in its file and included files but does not
     * leak back to the parent changeset after the include returns.
     */
    @Test
    void keepsLocalPropertiesInTheIncludeChain() throws IOException {
        write("db.changelog-master.xml", ChangelogTestSupport.changelog("""
                <include file="a.xml" relativeToChangelogFile="true"/>
                <changeSet id="002-root" author="a"><sql>SELECT ${x};</sql></changeSet>
                """));
        write("a.xml", ChangelogTestSupport.changelog("""
                <property name="x" value="local" global="false"/>
                <changeSet id="001-a" author="a"><sql>SELECT ${x};</sql></changeSet>
                """));

        List<ChangeSet> changesets = ChangelogModel.changesets(
                changelogRoot, changelogRoot.resolve("db.changelog-master.xml"));

        assertEquals("local", ChangelogTestSupport.byId(changesets, "001-a").normalisation().properties().get("x"));
        assertNull(ChangelogTestSupport.byId(changesets, "002-root").normalisation().properties().get("x"));
    }

    /**
     * A property scoped to another database does not shadow a later PostgreSQL
     * property of the same name.
     */
    @Test
    void ignoresPropertiesScopedToAnotherDatabase() throws IOException {
        write("changes.xml", ChangelogTestSupport.changelog("""
                <property name="x" value="oracle-value" dbms="oracle"/>
                <property name="x" value="postgres-value" dbms="postgresql"/>
                <changeSet id="001-use" author="a"><sql>SELECT ${x};</sql></changeSet>
                """));

        List<ChangeSet> changesets = ChangelogModel.changesets(
                changelogRoot, changelogRoot.resolve("db.changelog-master.xml"));

        assertEquals("postgres-value",
                ChangelogTestSupport.byId(changesets, "001-use").normalisation().properties().get("x"));
    }

    private void write(String relativePath, String content) throws IOException {
        Path file = changelogRoot.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
