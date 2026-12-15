package io.github.eyupmiduck.changelogvalidator.testing;

import io.github.eyupmiduck.changelogvalidator.PlpgsqlCheckImage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.engine.JupiterTestEngine;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.testkit.engine.EngineExecutionResults;
import org.junit.platform.testkit.engine.EngineTestKit;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the shared {@link PlpgsqlCheckContract} against a real
 * {@code plpgsql_check} image, and against a deliberately broken fixture, so
 * the inherited analyser test is proven to run and to fail.
 */
class PlpgsqlCheckContractTest extends PlpgsqlCheckContract {

    private static final String SCHEMA = "plpgsql_contract";

    private static final Configuration CONFIGURATION = new Configuration(
            "plpgsql_contract", "test", "test", "test", "test",
            PostgresTestBase.DEFAULT_POSTGRES_IMAGE, ChangelogTestSupport.MASTER_RESOURCE,
            "databasechangelog", "databasechangeloglock", null,
            PlpgsqlCheckContractTest::installPlpgsqlCheck);

    private static final ProjectProfile PROFILE = ProjectProfile.builder(CONFIGURATION)
            .managedSchemas(SCHEMA)
            .routineSchemas(SCHEMA)
            .plpgsqlWhitelistResource("testing/plpgsql-contract-whitelist.yml")
            .build();

    private static void installPlpgsqlCheck(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE EXTENSION IF NOT EXISTS plpgsql_check");
        }
    }

    /**
     * Creates a clean PL/pgSQL routine in the contract schema.
     *
     * @throws Exception if the fixture cannot be created
     */
    @BeforeAll
    void createCleanRoutine() throws Exception {
        String database = dsl.fetchOne("SELECT pg_catalog.current_database()").get(0, String.class);
        try (Connection admin = openAdminConnection(database);
             Statement statement = admin.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
            statement.execute("CREATE SCHEMA " + SCHEMA + " AUTHORIZATION "
                    + quoteIdentifier(configuration().ownerUser()));
        }
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + SCHEMA + ".clean() RETURNS integer"
                    + " LANGUAGE plpgsql IMMUTABLE SET search_path = pg_catalog, pg_temp"
                    + " AS $$ BEGIN RETURN 1; END; $$");
        }
    }

    @Override
    protected ProjectProfile projectProfile() {
        return PROFILE;
    }

    @Override
    protected String postgresImage() {
        return PlpgsqlCheckImage.requireAvailable();
    }

    @Override
    protected Collection<String> routineSchemas() {
        return List.of(SCHEMA);
    }

    /**
     * The allow-list and routine schemas come from the profile.
     */
    @Test
    void readsTheAllowListAndSchemasFromTheProfile() {
        assertEquals("testing/plpgsql-contract-whitelist.yml", whitelistResource());
        assertEquals(List.of(SCHEMA), routineSchemas());
    }

    /**
     * A contract subclass on a warned routine with an empty allow-list fails,
     * proving the inherited test is not a vacuous pass.
     */
    @Test
    void negativeContractFailsOnAnUnexpectedFinding() {
        EngineExecutionResults results = EngineTestKit.engine(new JupiterTestEngine())
                .selectors(DiscoverySelectors.selectClass(BadPlpgsqlContract.class))
                .execute();

        assertEquals(1, results.testEvents().failed().count(),
                () -> "the warned fixture should fail exactly one contract test; failed containers: "
                        + results.containerEvents().failed().count());
        List<String> failures = results.testEvents().failed()
                .map(event -> event.getRequiredPayload(TestExecutionResult.class))
                .map(result -> result.getThrowable().map(Throwable::getMessage).orElse(""))
                .toList();
        assertTrue(failures.getFirst().contains("unexpected plpgsql_check findings"),
                failures.getFirst());
        assertTrue(failures.getFirst().contains("warned"), failures.getFirst());
    }

    /**
     * A deliberately warned routine with an empty allow-list.
     */
    static class BadPlpgsqlContract extends PlpgsqlCheckContract {

        private static final String BAD_SCHEMA = "plpgsql_contract_bad";

        private static final ProjectProfile BAD_PROFILE = ProjectProfile.builder(CONFIGURATION)
                .managedSchemas(BAD_SCHEMA)
                .routineSchemas(BAD_SCHEMA)
                .plpgsqlWhitelistResource("testing/plpgsql-contract-whitelist.yml")
                .build();

        @BeforeAll
        void createWarnedRoutine() throws Exception {
            String database = dsl.fetchOne("SELECT pg_catalog.current_database()").get(0, String.class);
            try (Connection admin = openAdminConnection(database);
                 Statement statement = admin.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + BAD_SCHEMA + " CASCADE");
                statement.execute("CREATE SCHEMA " + BAD_SCHEMA + " AUTHORIZATION "
                        + quoteIdentifier(configuration().ownerUser()));
            }
            try (Connection owner = openOwnerConnection();
                 Statement statement = owner.createStatement()) {
                statement.execute("CREATE FUNCTION " + BAD_SCHEMA + ".warned() RETURNS integer"
                        + " LANGUAGE plpgsql AS $$ BEGIN RETURN missing_column + 1; END; $$");
            }
        }

        @Override
        protected ProjectProfile projectProfile() {
            return BAD_PROFILE;
        }

        @Override
        protected String postgresImage() {
            return PlpgsqlCheckImage.requireAvailable();
        }

        @Override
        protected Collection<String> routineSchemas() {
            return List.of(BAD_SCHEMA);
        }
    }
}
