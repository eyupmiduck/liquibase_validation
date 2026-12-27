package io.github.eyupmiduck.changelogvalidator.linter.sql;

import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.sql.TransactionForbiddenClassifier.Classification;
import io.github.eyupmiduck.changelogvalidator.linter.sql.TransactionForbiddenClassifier.Family;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link TransactionForbiddenClassifier}: each transaction-forbidden
 * family is recognised, the {@code ALTER TYPE ... ADD VALUE} version gate is
 * honoured, and statements that are allowed in a transaction (including
 * keywords inside strings) are not classified.
 */
class TransactionForbiddenClassifierTest {

    private static Stream<Arguments> forbiddenStatements() {
        return Stream.of(
                Arguments.of("CREATE INDEX CONCURRENTLY idx ON t (c);", Family.CREATE_INDEX_CONCURRENTLY),
                Arguments.of("CREATE UNIQUE INDEX CONCURRENTLY idx ON t (c);", Family.CREATE_INDEX_CONCURRENTLY),
                Arguments.of("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx ON t (c);",
                        Family.CREATE_INDEX_CONCURRENTLY),
                Arguments.of("DROP INDEX CONCURRENTLY idx;", Family.DROP_INDEX_CONCURRENTLY),
                Arguments.of("REINDEX INDEX CONCURRENTLY idx;", Family.REINDEX_CONCURRENTLY),
                Arguments.of("REINDEX TABLE CONCURRENTLY t;", Family.REINDEX_CONCURRENTLY),
                Arguments.of("REINDEX (CONCURRENTLY) TABLE t;", Family.REINDEX_CONCURRENTLY),
                Arguments.of("REINDEX (VERBOSE, CONCURRENTLY) INDEX i;", Family.REINDEX_CONCURRENTLY),
                Arguments.of("REINDEX DATABASE d;", Family.REINDEX),
                Arguments.of("REINDEX SYSTEM;", Family.REINDEX),
                Arguments.of("REINDEX SCHEMA s;", Family.REINDEX),
                Arguments.of("ALTER TABLE t DETACH PARTITION p CONCURRENTLY;",
                        Family.DETACH_PARTITION_CONCURRENTLY),
                Arguments.of("ALTER TABLE t DETACH PARTITION \"Q1_2024\" CONCURRENTLY;",
                        Family.DETACH_PARTITION_CONCURRENTLY),
                Arguments.of("ALTER TABLE t DETACH PARTITION sch.p CONCURRENTLY;",
                        Family.DETACH_PARTITION_CONCURRENTLY),
                Arguments.of("ALTER TABLE t DETACH PARTITION p1, DETACH PARTITION p2 CONCURRENTLY;",
                        Family.DETACH_PARTITION_CONCURRENTLY),
                Arguments.of("CREATE DATABASE d;", Family.CREATE_DATABASE),
                Arguments.of("DROP DATABASE d;", Family.DROP_DATABASE),
                Arguments.of("CREATE TABLESPACE ts LOCATION '/data/ts';", Family.CREATE_TABLESPACE),
                Arguments.of("DROP TABLESPACE ts;", Family.DROP_TABLESPACE),
                Arguments.of("ALTER SYSTEM SET x = '1';", Family.ALTER_SYSTEM),
                Arguments.of("VACUUM;", Family.VACUUM),
                Arguments.of("VACUUM FULL t;", Family.VACUUM),
                Arguments.of("CLUSTER;", Family.CLUSTER),
                Arguments.of("CLUSTER (VERBOSE);", Family.CLUSTER),
                Arguments.of("CLUSTER VERBOSE;", Family.CLUSTER),
                Arguments.of("ALTER DATABASE postgres SET TABLESPACE fast;",
                        Family.ALTER_DATABASE_SET_TABLESPACE),
                Arguments.of("CREATE SUBSCRIPTION sub CONNECTION 'host=h dbname=d' PUBLICATION pub;",
                        Family.CREATE_SUBSCRIPTION),
                Arguments.of("CREATE SUBSCRIPTION sub CONNECTION 'host=h dbname=d' PUBLICATION pub"
                        + " WITH (create_slot = true);", Family.CREATE_SUBSCRIPTION),
                Arguments.of("DROP SUBSCRIPTION sub;", Family.DROP_SUBSCRIPTION),
                Arguments.of("ALTER SUBSCRIPTION sub REFRESH PUBLICATION;",
                        Family.ALTER_SUBSCRIPTION_REFRESH_PUBLICATION),
                Arguments.of("ALTER SUBSCRIPTION sub SET PUBLICATION pub;",
                        Family.ALTER_SUBSCRIPTION_REFRESH_PUBLICATION),
                Arguments.of("ALTER SUBSCRIPTION sub ADD PUBLICATION pub WITH (refresh = true);",
                        Family.ALTER_SUBSCRIPTION_REFRESH_PUBLICATION),
                Arguments.of("ALTER SUBSCRIPTION sub DROP PUBLICATION pub WITH (refresh = on);",
                        Family.ALTER_SUBSCRIPTION_REFRESH_PUBLICATION),
                Arguments.of("DISCARD ALL;", Family.DISCARD_ALL),
                Arguments.of("COMMIT PREPARED 'gid';", Family.COMMIT_PREPARED),
                Arguments.of("ROLLBACK PREPARED 'gid';", Family.ROLLBACK_PREPARED));
    }

    private static Stream<Arguments> allowedStatements() {
        return Stream.of(
                Arguments.of("CREATE INDEX idx ON t (c);"),
                Arguments.of("CREATE INDEX IF NOT EXISTS idx ON t (c);"),
                Arguments.of("DROP INDEX idx;"),
                Arguments.of("REINDEX INDEX idx;"),
                Arguments.of("REINDEX TABLE idx;"),
                Arguments.of("REINDEX TABLE concurrently;"),
                Arguments.of("REINDEX INDEX public.concurrently;"),
                Arguments.of("REINDEX (CONCURRENTLY false) TABLE t;"),
                Arguments.of("REINDEX (CONCURRENTLY off) TABLE t;"),
                Arguments.of("REINDEX (CONCURRENTLY 0) TABLE t;"),
                Arguments.of("REINDEX (TABLESPACE concurrently) TABLE t;"),
                Arguments.of("REFRESH MATERIALIZED VIEW mv;"),
                Arguments.of("REFRESH MATERIALIZED VIEW concurrently;"),
                Arguments.of("REFRESH MATERIALIZED VIEW CONCURRENTLY mv;"),
                Arguments.of("REFRESH MATERIALIZED VIEW CONCURRENTLY sch.mv;"),
                Arguments.of("REFRESH MATERIALIZED VIEW CONCURRENTLY \"MV\";"),
                Arguments.of("CREATE TABLE t (c int);"),
                Arguments.of("ALTER TABLE t ADD COLUMN c int;"),
                Arguments.of("ALTER TABLE t DETACH PARTITION p;"),
                Arguments.of("ALTER TABLE t DETACH PARTITION concurrently;"),
                Arguments.of("ALTER TABLE t DETACH PARTITION \"concurrently\";"),
                Arguments.of("ALTER TABLE t DETACH PARTITION p FINALIZE;"),
                Arguments.of("CREATE SCHEMA x;"),
                Arguments.of("SELECT 1;"),
                Arguments.of("SELECT 'CREATE INDEX CONCURRENTLY';"),
                Arguments.of("SELECT 'DROP DATABASE d';"),
                Arguments.of("CLUSTER table_name;"),
                Arguments.of("CLUSTER VERBOSE table_name;"),
                Arguments.of("CLUSTER \"verbose\";"),
                Arguments.of("CLUSTER table_name USING table_name_pkey;"),
                Arguments.of("ALTER DATABASE postgres SET search_path TO public;"),
                Arguments.of("ALTER DATABASE postgres SET (TABLESPACE) = 'x';"),
                Arguments.of("CREATE SUBSCRIPTION sub CONNECTION 'host=h dbname=d' PUBLICATION pub"
                        + " WITH (create_slot = false);"),
                Arguments.of("CREATE SUBSCRIPTION sub CONNECTION 'host=h dbname=d' PUBLICATION pub"
                        + " WITH (connect = false);"),
                Arguments.of("CREATE SUBSCRIPTION sub CONNECTION 'host=h dbname=d' PUBLICATION pub"
                        + " WITH (slot_name = NONE);"),
                Arguments.of("CREATE SUBSCRIPTION sub CONNECTION 'host=h dbname=d' PUBLICATION pub"
                        + " WITH (create_slot = 'false');"),
                Arguments.of("CREATE SUBSCRIPTION sub CONNECTION 'host=h dbname=d' PUBLICATION pub"
                        + " WITH (slot_name = 'none');"),
                Arguments.of("ALTER SUBSCRIPTION sub SET PUBLICATION pub WITH (refresh = 'false');"),
                Arguments.of("ALTER SUBSCRIPTION sub SET PUBLICATION pub WITH (refresh = false);"),
                Arguments.of("ALTER SUBSCRIPTION sub ADD PUBLICATION pub WITH (refresh = off);"),
                Arguments.of("ALTER SUBSCRIPTION sub DROP PUBLICATION pub WITH (refresh = 0);"),
                Arguments.of("DISCARD PLANS;"),
                Arguments.of("COMMIT;"),
                Arguments.of("SELECT 'DISCARD ALL';"));
    }

    private static List<Family> families(String sql, Integer pgVersion) {
        return TransactionForbiddenClassifier.classify(
                        SqlLexer.tokenize(sql), SqlStatementSplitter.split(sql), pgVersion)
                .stream()
                .map(Classification::family)
                .toList();
    }

    /**
     * Each forbidden statement is classified as its family.
     *
     * @param sql      the statement
     * @param expected the expected family
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("forbiddenStatements")
    void classifiesForbiddenStatements(String sql, Family expected) {
        assertEquals(List.of(expected), families(sql, 17));
    }

    /**
     * Statements that a transaction permits are not classified.
     *
     * @param sql the statement
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("allowedStatements")
    void ignoresAllowedStatements(String sql) {
        assertTrue(families(sql, 17).isEmpty());
    }

    /**
     * {@code ALTER TYPE ... ADD VALUE} is forbidden before PostgreSQL 12 and
     * allowed from 12, and is not classified when the version is unknown.
     */
    @Test
    void versionGatesAlterTypeAddValue() {
        String sql = "ALTER TYPE mood ADD VALUE 'happy';";

        assertEquals(List.of(Family.ALTER_TYPE_ADD_VALUE), families(sql, 11));
        assertTrue(families(sql, 12).isEmpty());
        assertTrue(families(sql, null).isEmpty());
    }

    /**
     * The grammar forms must be adjacent, so an identifier named
     * {@code concurrently} or an {@code ADD} that is not {@code ADD VALUE} is not
     * misclassified.
     */
    @Test
    void requiresGrammarAdjacency() {
        assertTrue(families("CREATE INDEX idx ON t (concurrently);", 17).isEmpty());
        assertTrue(families("ALTER TYPE mood ADD ATTRIBUTE value int;", 11).isEmpty());
        assertTrue(families("ALTER TYPE comp ADD ATTRIBUTE (add value);", 11).isEmpty());
        assertTrue(families("ALTER TYPE comp ADD ATTRIBUTE (add value, other int);", 11).isEmpty());
    }

    /**
     * {@code familyOf} ignores trivia, so a direct caller may pass raw lexer
     * output and a comment between the partition name and the option does not
     * hide the option.
     */
    @Test
    void familyOfIgnoresTrivia() {
        String sql = "ALTER TABLE t DETACH PARTITION /*c*/ p CONCURRENTLY;";

        assertEquals(java.util.Optional.of(Family.DETACH_PARTITION_CONCURRENTLY),
                TransactionForbiddenClassifier.familyOf(SqlLexer.tokenize(sql), 17));
        // A trailing delimiter is not the required object name after the option.
        assertTrue(TransactionForbiddenClassifier.familyOf(
                SqlLexer.tokenize("REINDEX TABLE concurrently;"), 17).isEmpty());
        assertTrue(TransactionForbiddenClassifier.familyOf(
                SqlLexer.tokenize("REFRESH MATERIALIZED VIEW CONCURRENTLY;"), 17).isEmpty());
    }

    /**
     * Each statement is classified independently, with its source span.
     */
    @Test
    void classifiesEachStatement() {
        String sql = "CREATE SCHEMA x; CREATE INDEX CONCURRENTLY idx ON t (c);";

        List<Classification> classifications = TransactionForbiddenClassifier.classify(
                SqlLexer.tokenize(sql), SqlStatementSplitter.split(sql), 17);

        assertEquals(1, classifications.size());
        assertEquals(Family.CREATE_INDEX_CONCURRENTLY, classifications.getFirst().family());
        assertEquals("CREATE INDEX CONCURRENTLY idx ON t (c)", classifications.getFirst().statement().text());
    }

    /**
     * Empty input and comment-only input yield no classifications.
     */
    @Test
    void handlesEmptyInput() {
        assertTrue(families("", 17).isEmpty());
        assertTrue(families("-- CREATE INDEX CONCURRENTLY idx ON t (c);", 17).isEmpty());
    }

    /**
     * A leading UTF-8 BOM is trivia, not an ERROR token that defeats
     * start-anchored classification.
     */
    @Test
    void classifiesAStatementAfterALeadingBom() {
        assertEquals(Family.REINDEX_CONCURRENTLY,
                TransactionForbiddenClassifier.familyOf(
                        SqlLexer.tokenize("\uFEFFREINDEX INDEX CONCURRENTLY idx"), 17).orElseThrow());
    }

    /**
     * A configured committing CALL pattern classifies matching calls, but not
     * unrelated procedures.
     */
    @Test
    void classifiesConfiguredCommittingProcedures() {
        java.util.Set<String> patterns = java.util.Set.of("ddl_utils.ensure_*");

        assertEquals(java.util.Optional.of(Family.CALL_COMMITTING_PROCEDURE),
                TransactionForbiddenClassifier.familyOf(
                        SqlLexer.tokenize("CALL ddl_utils.ensure_schema('app');"), 17, patterns));
        assertTrue(TransactionForbiddenClassifier.familyOf(
                SqlLexer.tokenize("CALL other.proc();"), 17, patterns).isEmpty());
        assertTrue(TransactionForbiddenClassifier.familyOf(
                SqlLexer.tokenize("CALL ddl_utils.ensure_schema('app');"), 17).isEmpty());
    }

    /**
     * The slotless state can be carried across separate classify calls, and a
     * later ALTER that attaches a slot invalidates it so DROP is forbidden.
     */
    @Test
    void carriesAndInvalidatesSlotlessSubscriptionState() {
        TransactionForbiddenClassifier.State state = new TransactionForbiddenClassifier.State();
        String create = "CREATE SUBSCRIPTION sub CONNECTION 'host=h dbname=d' PUBLICATION pub"
                + " WITH (create_slot = 'false');";
        assertTrue(TransactionForbiddenClassifier.classify(SqlLexer.tokenize(create),
                SqlStatementSplitter.split(create), 17, java.util.Set.of(), state).isEmpty());
        String drop = "DROP SUBSCRIPTION sub;";
        assertTrue(TransactionForbiddenClassifier.classify(SqlLexer.tokenize(drop),
                SqlStatementSplitter.split(drop), 17, java.util.Set.of(), state).isEmpty());

        String reattached = "ALTER SUBSCRIPTION sub SET (slot_name = NONE);"
                + " ALTER SUBSCRIPTION sub SET (slot_name = 'my_slot');"
                + " DROP SUBSCRIPTION sub;";
        List<Family> families = TransactionForbiddenClassifier.classify(SqlLexer.tokenize(reattached),
                        SqlStatementSplitter.split(reattached), 17, java.util.Set.of(), new TransactionForbiddenClassifier.State())
                .stream().map(Classification::family).toList();
        assertEquals(List.of(Family.DROP_SUBSCRIPTION), families);
    }

    /**
     * Committing CALL patterns preserve quoted identifier case while folding
     * unquoted identifiers.
     */
    @Test
    void preservesQuotedIdentifierCaseInCommittingCallPatterns() {
        java.util.Set<String> pattern = java.util.Set.of("ddl_utils.ensure_*");
        assertTrue(TransactionForbiddenClassifier.familyOf(
                SqlLexer.tokenize("CALL \"Ddl_Utils\".\"Ensure_Schema\"();"), 17, pattern).isEmpty());
        assertTrue(TransactionForbiddenClassifier.familyOf(
                SqlLexer.tokenize("CALL DDL_Utils.Ensure_Schema('x');"), 17, pattern).isPresent());

        java.util.Set<String> quotedPattern = java.util.Set.of("\"Ddl_Utils\".\"Ensure_*\"");
        assertTrue(TransactionForbiddenClassifier.familyOf(
                SqlLexer.tokenize("CALL \"Ddl_Utils\".\"Ensure_Schema\"();"), 17, quotedPattern).isPresent());
        assertTrue(TransactionForbiddenClassifier.familyOf(
                SqlLexer.tokenize("CALL \"ddl_utils\".\"Ensure_Schema\"();"), 17, quotedPattern).isEmpty());
    }

    /**
     * Once a subscription's slot_name is set to NONE, dropping it is allowed
     * inside a transaction; otherwise DROP SUBSCRIPTION is forbidden.
     */
    @Test
    void tracksSlotlessDropSubscription() {
        String sql = "ALTER SUBSCRIPTION sub SET (slot_name = NONE); DROP SUBSCRIPTION sub;";
        assertTrue(TransactionForbiddenClassifier.classify(
                SqlLexer.tokenize(sql), SqlStatementSplitter.split(sql), 17).isEmpty());

        String stillAttached = "DROP SUBSCRIPTION other;";
        assertEquals(List.of(Family.DROP_SUBSCRIPTION),
                TransactionForbiddenClassifier.classify(SqlLexer.tokenize(stillAttached),
                                SqlStatementSplitter.split(stillAttached), 17).stream()
                        .map(Classification::family).toList());
    }
}
