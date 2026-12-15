package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.engine.JupiterTestEngine;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.testkit.engine.EngineExecutionResults;
import org.junit.platform.testkit.engine.EngineTestKit;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises {@link PostgresTestBase} against a real PostgreSQL: the shared
 * container, the template database built from the classpath changelog fixture,
 * the per-class cloned database and the shared introspection and SQLSTATE
 * helpers.
 */
class PostgresTestBaseTest extends PostgresTestBase {

    private static int digits(String value) {
        int end = 0;
        while (end < value.length() && Character.isDigit(value.charAt(end))) {
            end++;
        }
        return end;
    }

    /**
     * Administrative identifiers are quoted and embedded quotes are doubled.
     */
    @Test
    void quotesIdentifiers() {
        assertEquals("\"Order Lines\"", PostgresTestBase.quoteIdentifier("Order Lines"));
        assertEquals("\"a\"\"b\"", PostgresTestBase.quoteIdentifier("a\"b"));
    }

    /**
     * The server under test is the major named by {@code postgres.image}, so a
     * matrix leg cannot silently fall back to the default image.
     */
    @Test
    void serverMajorMatchesTheConfiguredImage() {
        String tag = io.github.eyupmiduck.changelogvalidator.PlpgsqlCheckImage.baseTag(postgresImage());
        int expected = Integer.parseInt(tag.substring(0, digits(tag)));
        int actual = dsl.fetchOne("SELECT current_setting('server_version_num')::int / 10000")
                .get(0, Integer.class);

        assertEquals(expected, actual,
                () -> "server version does not match postgres.image=" + postgresImage());
    }

    /**
     * The database-name suffix is name-derived, stable and wide enough that two
     * test classes do not share a database.
     */
    @Test
    void databaseNameSuffixIsWideAndStable() {
        String suffix = databaseNameSuffix(PostgresTestBaseTest.class);
        String other = databaseNameSuffix(UpgradeTestBaseTest.class);

        assertEquals(32, suffix.length(), "the suffix should carry 128 bits of hash");
        assertNotEquals(suffix, other);
        assertEquals(suffix, databaseNameSuffix(PostgresTestBaseTest.class));
    }

    /**
     * A scratch database left behind by an interrupted run is replaced, so the
     * next run does not fail with "database already exists".
     */
    @Test
    void createScratchDatabaseReplacesAStaleDatabase() throws Exception {
        String scratch = "test_scratch_" + databaseNameSuffix(getClass());
        try {
            createDatabase(scratch);
            createScratchDatabase(scratch);
            try (Connection connection = openAdminConnection(scratch)) {
                assertTrue(connection.isValid(5), "the recreated scratch database should be usable");
            }
        } finally {
            dropDatabase(scratch);
        }
    }

    /**
     * The private database is cloned from the migrated template and is usable.
     */
    @Test
    void connectsToAClonedTemplateDatabase() {
        assertTrue(databaseReady(), "the private database should be open");
        String owner = dsl.fetchOne("SELECT current_user::text").get(0, String.class);
        assertEquals(configuration().testUser(), owner,
                "the cloned database connection should use the test role");
    }

    /**
     * Two classes with the same database name but different master changelogs
     * each get a template built from their own configuration, so the first
     * class's migrated schema cannot silently win.
     */
    @Test
    void differentConfigurationsWithTheSameDatabaseNameGetTheirOwnTemplates() {
        EngineExecutionResults roundTrip =
                EngineTestKit.engine(new JupiterTestEngine())
                        .selectors(DiscoverySelectors.selectClass(RoundTripMasterFixture.class))
                        .execute();
        assertEquals(0, roundTrip.testEvents().failed().count(),
                () -> "the round-trip template fixture should see its own schema; failures: "
                        + roundTrip.testEvents().failed().count());
        assertEquals(0, roundTrip.containerEvents().failed().count(),
                () -> "the round-trip template should prepare: "
                        + roundTrip.containerEvents().failed().count());

        EngineExecutionResults placeholder =
                EngineTestKit.engine(new JupiterTestEngine())
                        .selectors(DiscoverySelectors.selectClass(PlaceholderMasterFixture.class))
                        .execute();
        assertEquals(0, placeholder.testEvents().failed().count(),
                "the placeholder template fixture must not inherit the round-trip schema");
        assertEquals(0, placeholder.containerEvents().failed().count(),
                "the placeholder template should prepare");
    }

    /**
     * A table and column created in the private database are visible to the
     * shared introspection helpers.
     */
    @Test
    void introspectsTablesAndColumns() {
        assertFalse(tableExists("probe_table"), "the table should not exist yet");

        dsl.execute("CREATE TABLE probe_table (id integer NOT NULL, name text)");
        try {
            assertTrue(tableExists("probe_table"), "the table should exist");
            assertTrue(tableExists(PUBLIC_SCHEMA, "probe_table"), "the table should exist in public");
            assertTrue(hasColumn(PUBLIC_SCHEMA, "probe_table", "id"), "the id column should exist");
            assertFalse(hasColumn(PUBLIC_SCHEMA, "probe_table", "missing"), "the missing column should not exist");
            assertEquals("integer", columnAttribute(PUBLIC_SCHEMA, "probe_table", "id", "data_type"));
            assertFalse(triggerExists(PUBLIC_SCHEMA, "probe_table", "no_such_trigger"));
        } finally {
            dsl.execute("DROP TABLE probe_table");
        }
    }

    /**
     * A domain check violation is reported through the shared SQLSTATE
     * helpers, and a second connection opens as the test role.
     */
    @Test
    void assertsSqlStateAndOpensASecondConnection() throws Exception {
        dsl.execute("CREATE DOMAIN probe_positive AS integer CHECK (VALUE > 0)");
        try {
            assertDomainViolation(() -> dsl.fetchValue("SELECT (-1)::probe_positive"));
        } finally {
            dsl.execute("DROP DOMAIN probe_positive");
        }

        try (Connection other = openTestConnection()) {
            assertFalse(other.isClosed(), "the second connection should be usable");
        }
    }

    /**
     * The owner connection can create objects the test role's cloned database
     * sees.
     */
    @Test
    void opensAnOwnerConnection() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            assertFalse(owner.isClosed(), "the owner connection should be usable");
        }
    }

    /**
     * The shared table helpers create a table as the test role and drop it
     * again.
     */
    @Test
    void createsAndDropsATestTable() {
        assertFalse(tableExists("probe_owned"), "the table should not exist yet");
        createTestTable("probe_owned", "id integer");
        try {
            assertTrue(tableExists("probe_owned"), "the table should exist");
        } finally {
            dropTestTable("probe_owned");
        }
        assertFalse(tableExists("probe_owned"), "the table should be dropped");
    }

    /**
     * The column and constraint helpers read identity, storage, compression,
     * generated, nullability, default and validation attributes.
     */
    @Test
    void introspectsColumnAndConstraintAttributes() {
        createTestTable("probe_columns",
                "id bigint GENERATED BY DEFAULT AS IDENTITY NOT NULL, "
                        + "name text DEFAULT 'x', amount integer, "
                        + "doubled integer GENERATED ALWAYS AS (amount * 2) STORED, "
                        + "CONSTRAINT probe_id_check CHECK (id > 0)");
        try {
            dsl.execute("ALTER TABLE probe_columns"
                    + " ADD CONSTRAINT probe_amount_check CHECK (amount >= 0) NOT VALID");

            assertEquals("d", columnIdentity(PUBLIC_SCHEMA, "probe_columns", "id"));
            assertFalse(isGenerated(PUBLIC_SCHEMA, "probe_columns", "id"));
            assertEquals("plain", columnStorage(PUBLIC_SCHEMA, "probe_columns", "id"));
            assertEquals("default", columnCompression(PUBLIC_SCHEMA, "probe_columns", "name"));
            assertTrue(isGenerated(PUBLIC_SCHEMA, "probe_columns", "doubled"));

            assertNotNullable(PUBLIC_SCHEMA, "probe_columns", "id");
            assertNullable(PUBLIC_SCHEMA, "probe_columns", "name");
            assertColumnDefault(PUBLIC_SCHEMA, "probe_columns", "name", "'x'");
            assertNoColumnDefault(PUBLIC_SCHEMA, "probe_columns", "amount");

            assertTrue(constraintExists(PUBLIC_SCHEMA, "probe_columns", "probe_id_check"));
            assertTrue(constraintExists(PUBLIC_SCHEMA, "probe_id_check"));
            assertEquals("c", constraintType(PUBLIC_SCHEMA, "probe_id_check"));
            assertValidated(PUBLIC_SCHEMA, "probe_columns", "probe_id_check");
            assertNotValidated(PUBLIC_SCHEMA, "probe_columns", "probe_amount_check");
        } finally {
            dropTestTable("probe_columns");
        }
    }

    /**
     * The lock waiter resolves a schema-qualified table instead of assuming the
     * current schema.
     */
    @Test
    void resolvesNonPublicTableSchema() throws Exception {
        dsl.execute("CREATE SCHEMA lock_schema");
        try {
            dsl.execute("CREATE TABLE lock_schema.probe_lock (id integer)");
            try (Connection other = openTestConnection()) {
                int holderPid = holdTableLock(other, "lock_schema.probe_lock", "ACCESS SHARE");
                awaitTableLockHeld("lock_schema.probe_lock", "AccessShareLock", holderPid);
            }
        } finally {
            dsl.execute("DROP SCHEMA IF EXISTS lock_schema CASCADE");
        }
    }

    /**
     * A call blocked by another session's ACCESS SHARE lock gives up with
     * {@code lock_timeout}'s SQLSTATE through the shared lock helpers.
     */
    @Test
    void givesUpWhileAnotherSessionHoldsAnAccessShareLock() throws Exception {
        createTestTable("probe_lock", "id integer");
        dsl.execute("SET lock_timeout = '100ms'");
        try {
            assertGivesUpWhileTableLocked("probe_lock", 5_000, () ->
                    dsl.execute("ALTER TABLE probe_lock ADD COLUMN blocked integer"));
        } finally {
            dsl.execute("SET lock_timeout = DEFAULT");
            dropTestTable("probe_lock");
        }
    }

    /**
     * A call blocked by another session's lock completes once that session
     * releases it through the shared {@code runWhileTableLocked} helper.
     */
    @Test
    void runsUntilAnotherSessionReleasesItsTableLock() {
        createTestTable("probe_run_lock", "id integer");
        try {
            runWhileTableLocked("probe_run_lock", 300, () ->
                    dsl.execute("ALTER TABLE probe_run_lock ADD COLUMN added integer"));

            assertTrue(hasColumn(PUBLIC_SCHEMA, "probe_run_lock", "added"));
        } finally {
            dropTestTable("probe_run_lock");
        }
    }

    /**
     * A test class with the same database name as {@link PostgresTestBaseTest}
     * but the round-trip master changelog.
     */
    static class RoundTripMasterFixture extends PostgresTestBase {

        private static final ProjectProfile PROFILE = ProjectProfile.builder(
                        new Configuration("test", "test", "test", "test", "test",
                                DEFAULT_POSTGRES_IMAGE,
                                "db/changelog-roundtrip/db.changelog-master.xml",
                                "databasechangelog", "databasechangeloglock", null, null))
                .managedSchemas("roundtrip_app")
                .build();

        @Override
        protected ProjectProfile projectProfile() {
            return PROFILE;
        }

        @Test
        void templateWasBuiltFromTheRoundTripChangelog() {
            assertTrue(relationExists("roundtrip_app", "widget"));
        }
    }

    /**
     * A test class with the same database name but the placeholder master, which
     * must not see the round-trip schema.
     */
    static class PlaceholderMasterFixture extends PostgresTestBase {

        private static final ProjectProfile PROFILE = ProjectProfile.builder(
                        new Configuration("test", "test", "test", "test", "test",
                                DEFAULT_POSTGRES_IMAGE, ChangelogTestSupport.MASTER_RESOURCE,
                                "databasechangelog", "databasechangeloglock", null, null))
                .managedSchemas(PUBLIC_SCHEMA)
                .build();

        @Override
        protected ProjectProfile projectProfile() {
            return PROFILE;
        }

        @Test
        void templateDoesNotContainAnotherConfigurationsSchema() {
            assertFalse(relationExists("roundtrip_app", "widget"));
        }
    }
}
