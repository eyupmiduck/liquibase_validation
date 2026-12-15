package io.github.eyupmiduck.changelogvalidator.linter.sql;

import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.testing.PostgresTestBase;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Confirms against a real PostgreSQL server that {@code REFRESH MATERIALIZED
 * VIEW CONCURRENTLY} is permitted inside a transaction and therefore must not be
 * classified as transaction-forbidden.
 */
class TransactionForbiddenClassifierPostgresTest extends PostgresTestBase {

    /**
     * Refreshing a materialized view concurrently inside a transaction succeeds.
     */
    @Test
    void refreshMaterializedViewConcurrentlyRunsInsideTransaction() {
        dsl.execute("DROP MATERIALIZED VIEW IF EXISTS probe_tx_mv");
        dsl.execute("DROP TABLE IF EXISTS probe_tx_mv_base");
        dsl.execute("CREATE TABLE probe_tx_mv_base (x int)");
        dsl.execute("INSERT INTO probe_tx_mv_base VALUES (1)");
        dsl.execute("CREATE MATERIALIZED VIEW probe_tx_mv AS SELECT * FROM probe_tx_mv_base");
        dsl.execute("CREATE UNIQUE INDEX probe_tx_mv_x ON probe_tx_mv (x)");
        try {
            dsl.transaction(configuration ->
                    configuration.dsl().execute("REFRESH MATERIALIZED VIEW CONCURRENTLY probe_tx_mv"));

            assertTrue(TransactionForbiddenClassifier.familyOf(
                    SqlLexer.tokenize("REFRESH MATERIALIZED VIEW CONCURRENTLY probe_tx_mv"), 17).isEmpty());
        } finally {
            dsl.execute("DROP MATERIALIZED VIEW IF EXISTS probe_tx_mv");
            dsl.execute("DROP TABLE IF EXISTS probe_tx_mv_base");
        }
    }
}
