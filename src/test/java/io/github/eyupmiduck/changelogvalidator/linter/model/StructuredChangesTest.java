package io.github.eyupmiduck.changelogvalidator.linter.model;

import io.github.eyupmiduck.changelogvalidator.ChangelogTestSupport;
import io.github.eyupmiduck.changelogvalidator.linter.Finding;
import io.github.eyupmiduck.changelogvalidator.linter.Linter;
import io.github.eyupmiduck.changelogvalidator.linter.Severity;
import io.github.eyupmiduck.changelogvalidator.linter.config.LinterConfig;
import io.github.eyupmiduck.changelogvalidator.linter.rules.BlockRawAlterTableRule;
import io.github.eyupmiduck.changelogvalidator.linter.rules.RequireNotValidConstraintRule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that {@link ChangelogModel} renders the structured Liquibase change
 * types the rules need into valid PostgreSQL SQL, and that a change missing a
 * required attribute contributes no source instead of invalid SQL.
 */
class StructuredChangesTest {

    @TempDir
    Path root;

    private ChangeSet changeSet(String body) throws IOException {
        Path master = root.resolve("master.xml");
        Files.writeString(master, ChangelogTestSupport.changelog("""
                <changeSet id="001" author="a">
                %s
                </changeSet>
                """.formatted(body)));
        return ChangelogModel.changesets(root, master).getFirst();
    }

    private String rendered(String change) throws IOException {
        List<SqlSource> sources = changeSet(change).sqlSources();
        return sources.isEmpty() ? null : sources.getFirst().text();
    }

    @Test
    void rendersAddColumn() throws IOException {
        assertEquals("ALTER TABLE t ADD COLUMN c int;",
                rendered("<addColumn tableName=\"t\"><column name=\"c\" type=\"int\"/></addColumn>"));
        assertEquals("ALTER TABLE s.t ADD COLUMN a int, ADD COLUMN b text;",
                rendered("<addColumn schemaName=\"s\" tableName=\"t\">"
                        + "<column name=\"a\" type=\"int\"/><column name=\"b\" type=\"text\"/></addColumn>"));
        assertEquals("ALTER TABLE t ADD COLUMN c int NOT NULL;",
                rendered("<addColumn tableName=\"t\"><column name=\"c\" type=\"int\">"
                        + "<constraints nullable=\"false\"/></column></addColumn>"));
        assertNull(rendered("<addColumn tableName=\"t\"><column name=\"c\"/></addColumn>"));
    }

    @Test
    void rendersDropColumn() throws IOException {
        assertEquals("ALTER TABLE t DROP COLUMN c;",
                rendered("<dropColumn tableName=\"t\" columnName=\"c\"/>"));
        assertEquals("ALTER TABLE t DROP COLUMN a, DROP COLUMN b;",
                rendered("<dropColumn tableName=\"t\">"
                        + "<column name=\"a\"/><column name=\"b\"/></dropColumn>"));
        assertNull(rendered("<dropColumn tableName=\"t\"/>"));
    }

    @Test
    void rendersRenameColumn() throws IOException {
        assertEquals("ALTER TABLE t RENAME COLUMN a TO b;",
                rendered("<renameColumn tableName=\"t\" oldColumnName=\"a\" newColumnName=\"b\"/>"));
        assertNull(rendered("<renameColumn tableName=\"t\" oldColumnName=\"a\"/>"));
    }

    @Test
    void rendersModifyDataType() throws IOException {
        assertEquals("ALTER TABLE t ALTER COLUMN c TYPE bigint;",
                rendered("<modifyDataType tableName=\"t\" columnName=\"c\" newDataType=\"bigint\"/>"));
        assertNull(rendered("<modifyDataType tableName=\"t\" columnName=\"c\"/>"));
    }

    @Test
    void rendersNotNullConstraints() throws IOException {
        assertEquals("ALTER TABLE t ALTER COLUMN c SET NOT NULL;",
                rendered("<addNotNullConstraint tableName=\"t\" columnName=\"c\"/>"));
        assertEquals("ALTER TABLE t ALTER COLUMN c DROP NOT NULL;",
                rendered("<dropNotNullConstraint tableName=\"t\" columnName=\"c\"/>"));
        assertNull(rendered("<addNotNullConstraint tableName=\"t\"/>"));
    }

    @Test
    void rendersDefaultValues() throws IOException {
        assertEquals("ALTER TABLE t ALTER COLUMN c SET DEFAULT 'x';",
                rendered("<addDefaultValue tableName=\"t\" columnName=\"c\" defaultValue=\"x\"/>"));
        assertEquals("ALTER TABLE t ALTER COLUMN c SET DEFAULT 1;",
                rendered("<addDefaultValue tableName=\"t\" columnName=\"c\" defaultValueNumeric=\"1\"/>"));
        assertEquals("ALTER TABLE t ALTER COLUMN c SET DEFAULT TRUE;",
                rendered("<addDefaultValue tableName=\"t\" columnName=\"c\" defaultValueBoolean=\"true\"/>"));
        assertEquals("ALTER TABLE t ALTER COLUMN c SET DEFAULT now();",
                rendered("<addDefaultValue tableName=\"t\" columnName=\"c\" defaultValueComputed=\"now()\"/>"));
        assertEquals("ALTER TABLE t ALTER COLUMN c SET DEFAULT nextval('s.q'::regclass);",
                rendered("<addDefaultValue tableName=\"t\" columnName=\"c\""
                        + " defaultValueSequenceNext=\"s.q\"/>"));
        assertEquals("ALTER TABLE t ALTER COLUMN c DROP DEFAULT;",
                rendered("<dropDefaultValue tableName=\"t\" columnName=\"c\"/>"));
        assertNull(rendered("<addDefaultValue tableName=\"t\" columnName=\"c\"/>"));
    }

    @Test
    void rendersForeignKey() throws IOException {
        assertEquals("ALTER TABLE s.t ADD CONSTRAINT fk FOREIGN KEY (a, b) REFERENCES r.u (x, y)"
                        + " ON DELETE CASCADE ON UPDATE SET NULL DEFERRABLE INITIALLY DEFERRED NOT VALID;",
                rendered("<addForeignKeyConstraint baseTableSchemaName=\"s\" baseTableName=\"t\""
                        + " baseColumnNames=\"a, b\" referencedTableSchemaName=\"r\""
                        + " referencedTableName=\"u\" referencedColumnNames=\"x, y\""
                        + " constraintName=\"fk\" onDelete=\"CASCADE\" onUpdate=\"SET NULL\""
                        + " deferrable=\"true\" initiallyDeferred=\"true\" validate=\"false\"/>"));
        assertNull(rendered("<addForeignKeyConstraint baseTableName=\"t\" baseColumnNames=\"a\""
                + " referencedTableName=\"u\"/>"));
    }

    @Test
    void rendersUniqueAndCheckConstraints() throws IOException {
        assertEquals("ALTER TABLE t ADD CONSTRAINT uq UNIQUE (a, b);",
                rendered("<addUniqueConstraint tableName=\"t\" columnNames=\"a, b\""
                        + " constraintName=\"uq\" validate=\"false\"/>"));
        assertEquals("ALTER TABLE t ADD CONSTRAINT ck CHECK (c > 0);",
                rendered("<addCheckConstraint tableName=\"t\" constraintName=\"ck\""
                        + " constraintBody=\"c > 0\"/>"));
        assertEquals("ALTER TABLE t ADD CHECK (c > 0) NOT VALID;",
                rendered("<addCheckConstraint tableName=\"t\" constraintBody=\"c > 0\""
                        + " validate=\"false\"/>"));
        assertNull(rendered("<addCheckConstraint tableName=\"t\"/>"));
    }

    @Test
    void rendersPrimaryKeyAndDrop() throws IOException {
        assertEquals("ALTER TABLE t ADD CONSTRAINT pk PRIMARY KEY (a, b);",
                rendered("<addPrimaryKey tableName=\"t\" columnNames=\"a, b\" constraintName=\"pk\"/>"));
        assertEquals("ALTER TABLE t ADD CONSTRAINT pk PRIMARY KEY USING INDEX t_pkey_idx;",
                rendered("<addPrimaryKey tableName=\"t\" forIndexName=\"t_pkey_idx\""
                        + " constraintName=\"pk\"/>"));
        assertNull(rendered("<addPrimaryKey tableName=\"t\" forIndexName=\"i\""
                + " forIndexSchemaName=\"other\"/>"));
        assertEquals("ALTER TABLE t DROP CONSTRAINT pk;",
                rendered("<dropPrimaryKey tableName=\"t\" constraintName=\"pk\"/>"));
        assertNull(rendered("<dropPrimaryKey tableName=\"t\"/>"));
    }

    @Test
    void rendersSequences() throws IOException {
        assertEquals("CREATE SEQUENCE s.q AS bigint INCREMENT BY 2 MINVALUE 1 MAXVALUE 100"
                        + " START WITH 5 CACHE 10 CYCLE;",
                rendered("<createSequence schemaName=\"s\" sequenceName=\"q\" dataType=\"bigint\""
                        + " incrementBy=\"2\" minValue=\"1\" maxValue=\"100\" startValue=\"5\""
                        + " cacheSize=\"10\" cycle=\"true\" ordered=\"true\"/>"));
        assertEquals("CREATE SEQUENCE q;",
                rendered("<createSequence sequenceName=\"q\"/>"));
        assertEquals("DROP SEQUENCE s.q;",
                rendered("<dropSequence schemaName=\"s\" sequenceName=\"q\"/>"));
        assertNull(rendered("<createSequence/>"));
    }

    /**
     * The NO MINVALUE/NO MAXVALUE token must belong to its own bound, so a
     * mismatched value is ignored rather than rendered as the other bound.
     */
    @Test
    void bindsNoValueTokensToTheirOwnBound() throws IOException {
        assertEquals("CREATE SEQUENCE q NO MINVALUE;",
                rendered("<createSequence sequenceName=\"q\" minValue=\"NOMINVALUE\"/>"));
        assertEquals("CREATE SEQUENCE q NO MAXVALUE;",
                rendered("<createSequence sequenceName=\"q\" maxValue=\"NOMAXVALUE\"/>"));
        assertEquals("CREATE SEQUENCE q;",
                rendered("<createSequence sequenceName=\"q\" minValue=\"NOMAXVALUE\"/>"));
        assertEquals("CREATE SEQUENCE q;",
                rendered("<createSequence sequenceName=\"q\" maxValue=\"NOMINVALUE\"/>"));
    }

    /**
     * An index name is optional in Liquibase; PostgreSQL generates one, so the
     * change still contributes the CREATE INDEX the token rules need.
     */
    @Test
    void rendersAnUnnamedIndex() throws IOException {
        assertEquals("CREATE INDEX ON t (c);",
                rendered("<createIndex tableName=\"t\"><column name=\"c\"/></createIndex>"));
        assertEquals("CREATE UNIQUE INDEX ON t (c);",
                rendered("<createIndex tableName=\"t\" unique=\"true\">"
                        + "<column name=\"c\"/></createIndex>"));
    }

    @Test
    void rendersAStructuredRollback() throws IOException {
        ChangeSet changeSet = changeSet("<sql>SELECT 1;</sql>"
                + "<rollback><dropColumn tableName=\"t\" columnName=\"c\"/></rollback>");

        assertEquals("ALTER TABLE t DROP COLUMN c;", changeSet.rollbackSources().getFirst().text());
    }

    /**
     * A mergeColumns joinString containing a quote is escaped inside the
     * generated SQL string literal instead of terminating it early.
     */
    @Test
    void escapesJoinStringQuotesInMergeColumns() throws IOException {
        String sql = rendered("<mergeColumns tableName=\"t\" column1Name=\"a\" column2Name=\"b\""
                + " joinString=\"O'Reilly\" finalColumnName=\"ab\" finalColumnType=\"text\"/>");

        assertEquals("ALTER TABLE t ADD COLUMN ab text; "
                + "UPDATE t SET ab = a || 'O''Reilly' || b; "
                + "ALTER TABLE t DROP COLUMN a, DROP COLUMN b;", sql);
    }

    /**
     * The remaining ALTER/DROP-producing structured types render representative
     * PostgreSQL SQL so token rules cannot be bypassed by using them.
     */
    @Test
    void rendersRemainingTableAndViewChanges() throws IOException {
        assertEquals("ALTER TABLE app.orders RENAME TO orders_old;",
                rendered("<renameTable schemaName=\"app\" oldTableName=\"orders\""
                        + " newTableName=\"orders_old\"/>"));
        assertEquals("DROP TABLE app.tmp;",
                rendered("<dropTable schemaName=\"app\" tableName=\"tmp\"/>"));
        assertEquals("DROP VIEW app.v;",
                rendered("<dropView schemaName=\"app\" viewName=\"v\"/>"));
        assertEquals("DROP VIEW IF EXISTS app.v;",
                rendered("<dropView schemaName=\"app\" viewName=\"v\" ifExists=\"true\"/>"));
        assertEquals("ALTER VIEW app.v RENAME TO v_old;",
                rendered("<renameView schemaName=\"app\" oldViewName=\"v\" newViewName=\"v_old\"/>"));
        assertEquals("ALTER TABLE app.lines DROP CONSTRAINT lines_order_fk;",
                rendered("<dropForeignKeyConstraint baseTableSchemaName=\"app\""
                        + " baseTableName=\"lines\" constraintName=\"lines_order_fk\"/>"));
        assertEquals("ALTER TABLE app.t DROP CONSTRAINT t_c_key;",
                rendered("<dropUniqueConstraint schemaName=\"app\" tableName=\"t\""
                        + " constraintName=\"t_c_key\"/>"));
        assertEquals("ALTER TABLE app.t ALTER COLUMN id ADD GENERATED BY DEFAULT AS IDENTITY;",
                rendered("<addAutoIncrement schemaName=\"app\" tableName=\"t\" columnName=\"id\"/>"));
        assertTrue(rendered("<addLookupTable existingTableName=\"orders\" existingColumnName=\"status\""
                + " newTableName=\"order_status\" newColumnName=\"status\"/>")
                .contains("ALTER TABLE orders ADD CONSTRAINT lookup_fk FOREIGN KEY (status)"));
        assertTrue(rendered("<mergeColumns tableName=\"t\" column1Name=\"a\" column2Name=\"b\""
                + " joinString=\" \" finalColumnName=\"ab\" finalColumnType=\"text\"/>")
                .contains("ALTER TABLE t ADD COLUMN ab text;"));
        assertEquals("ALTER TABLE app.t DROP CONSTRAINT all_foreign_keys;",
                rendered("<dropAllForeignKeyConstraints baseTableSchemaName=\"app\""
                        + " baseTableName=\"t\"/>"));
        assertNull(rendered("<renameTable tableName=\"t\"/>"));
        assertNull(rendered("<dropTable/>"));
        assertNull(rendered("<dropView/>"));
        assertNull(rendered("<renameView oldViewName=\"v\"/>"));
        assertNull(rendered("<dropForeignKeyConstraint baseTableName=\"t\"/>"));
        assertNull(rendered("<dropUniqueConstraint tableName=\"t\"/>"));
        assertNull(rendered("<addAutoIncrement tableName=\"t\"/>"));
        assertNull(rendered("<addLookupTable existingTableName=\"t\"/>"));
        assertNull(rendered("<mergeColumns tableName=\"t\"/>"));
        assertNull(rendered("<dropAllForeignKeyConstraints/>"));
    }

    /**
     * Each newly rendered table-altering structured change is reported by
     * {@code block-raw-alter-table}, and a structured drop without IF EXISTS is
     * reported by {@code require-if-exists-on-drop}.
     */
    @Test
    void remainingStructuredChangesAreVisibleToRules() throws Exception {
        for (String change : List.of(
                "<renameTable oldTableName=\"t\" newTableName=\"t2\"/>",
                "<dropForeignKeyConstraint baseTableName=\"t\" constraintName=\"fk\"/>",
                "<dropUniqueConstraint tableName=\"t\" constraintName=\"uq\"/>",
                "<addAutoIncrement tableName=\"t\" columnName=\"id\"/>",
                "<addLookupTable existingTableName=\"t\" existingColumnName=\"c\""
                        + " newTableName=\"lookup\" newColumnName=\"c\"/>",
                "<mergeColumns tableName=\"t\" column1Name=\"a\" column2Name=\"b\""
                        + " joinString=\" \" finalColumnName=\"c\" finalColumnType=\"text\"/>",
                "<dropAllForeignKeyConstraints baseTableName=\"t\"/>")) {
            ChangeSet changeSet = changeSet(change);
            List<Finding> findings = Linter.withRules(List.of(new BlockRawAlterTableRule()))
                    .lint(List.of(changeSet));
            assertTrue(!findings.isEmpty(), change);
        }

        ChangeSet drop = changeSet("<dropTable tableName=\"t\"/>");
        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(),
                List.of("require-if-exists-on-drop"), Map.of());
        List<Finding> findings = new Linter(List.of(
                new io.github.eyupmiduck.changelogvalidator.linter.rules.RequireIfExistsOnDropRule()), config)
                .lint(List.of(drop));
        assertEquals(1, findings.size(), findings.toString());
        assertEquals("require-if-exists-on-drop", findings.getFirst().ruleId());
    }

    @Test
    void structuredAddColumnIsVisibleToRules() throws Exception {
        ChangeSet changeSet = changeSet(
                "<addColumn tableName=\"t\"><column name=\"c\" type=\"int\"/></addColumn>");

        List<Finding> findings = Linter.withRules(List.of(new BlockRawAlterTableRule()))
                .lint(List.of(changeSet));

        assertEquals(1, findings.size());
        assertEquals(BlockRawAlterTableRule.ID, findings.getFirst().ruleId());
    }

    @Test
    void structuredCheckConstraintIsVisibleToTheNotValidRule() throws Exception {
        ChangeSet changeSet = changeSet(
                "<addCheckConstraint tableName=\"t\" constraintBody=\"c > 0\"/>");
        LinterConfig config = new LinterConfig(null, Severity.ERROR, List.of(),
                List.of(RequireNotValidConstraintRule.ID), Map.of());

        List<Finding> findings = new Linter(List.of(new RequireNotValidConstraintRule()), config)
                .lint(List.of(changeSet));

        assertEquals(1, findings.size());
        assertEquals(RequireNotValidConstraintRule.ID, findings.getFirst().ruleId());
    }

    @Test
    void skipsChangesWithMissingRequiredAttributes() throws IOException {
        for (String change : List.of(
                "<addColumn tableName=\"t\"/>",
                "<dropColumn tableName=\"t\"/>",
                "<renameColumn tableName=\"t\" newColumnName=\"b\"/>",
                "<modifyDataType tableName=\"t\" columnName=\"c\"/>",
                "<addNotNullConstraint tableName=\"t\"/>",
                "<addDefaultValue tableName=\"t\" columnName=\"c\"/>",
                "<dropDefaultValue tableName=\"t\"/>",
                "<addForeignKeyConstraint baseTableName=\"t\" baseColumnNames=\"a\"/>",
                "<addUniqueConstraint tableName=\"t\"/>",
                "<addCheckConstraint tableName=\"t\"/>",
                "<addPrimaryKey tableName=\"t\"/>",
                "<dropPrimaryKey tableName=\"t\"/>",
                "<createSequence/>",
                "<dropSequence/>")) {
            assertNull(rendered(change), change);
        }
    }
}
