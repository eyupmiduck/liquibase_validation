package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Exercises {@link RoutineAssertions} against a real PostgreSQL: the
 * audit-column catalog check and behavioral probe, and the allow-list plumbing
 * of the plpgsql_check assertion.
 *
 * <p>The audited fixture is created in this class's private database rather than
 * via {@code installExtensions}, because the shared container prepares its
 * template once per JVM and only the first database test class's
 * {@code installExtensions} runs; a per-class fixture keeps this test
 * independent of class execution order.
 */
class RoutineAssertionsTest extends PostgresTestBase {

    /**
     * Creates the audited schema, table and trigger in this class's private
     * database.
     */
    @BeforeAll
    void createAuditedFixture() throws Exception {
        String database = dsl.fetchOne("SELECT pg_catalog.current_database()").get(0, String.class);
        try (Connection admin = openAdminConnection(database);
             var statement = admin.createStatement()) {
            statement.execute("CREATE SCHEMA audited");
            statement.execute("""
                    CREATE TABLE audited.widget (
                        id integer,
                        created_at timestamptz NOT NULL DEFAULT now(),
                        updated_at timestamptz NOT NULL DEFAULT now()
                    )""");
            statement.execute("""
                    CREATE FUNCTION audited.set_updated_at() RETURNS trigger
                    LANGUAGE plpgsql AS $$
                    BEGIN
                        NEW.updated_at := now();
                        RETURN NEW;
                    END;
                    $$""");
            statement.execute("""
                    CREATE TRIGGER widget_set_updated_at
                        BEFORE UPDATE ON audited.widget
                        FOR EACH ROW EXECUTE FUNCTION audited.set_updated_at()
                    """);
        }
    }

    /**
     * The audited table follows the convention and its trigger refreshes
     * {@code updated_at}.
     */
    @Test
    void checksAuditColumnsAndProbe() throws Exception {
        dsl.execute("INSERT INTO audited.widget (id) VALUES (1)");
        try (Connection owner = openOwnerConnection()) {
            RoutineAssertions.assertAuditColumnsFollowConvention(owner, List.of("audited"));
            RoutineAssertions.assertUpdateTriggerRefreshesAuditColumns(owner, "audited", List.of("widget"));
            RoutineAssertions.assertUpdateTriggerRefreshesAuditColumns(
                    owner, Map.of("audited", List.of("widget")));
        }
    }

    /**
     * A table that violates the convention is reported.
     */
    @Test
    void rejectsATableMissingAuditColumns() throws Exception {
        dsl.execute("CREATE TABLE audited.unaudited (id integer)");
        try (Connection owner = openOwnerConnection()) {
            assertThrows(AssertionError.class,
                    () -> RoutineAssertions.assertAuditColumnsFollowConvention(owner, List.of("audited")));
        } finally {
            dsl.execute("DROP TABLE audited.unaudited");
        }
    }

    /**
     * A schema set with no base table is rejected instead of passing vacuously.
     */
    @Test
    void rejectsASchemaWithoutTables() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            assertThrows(AssertionError.class,
                    () -> RoutineAssertions.assertAuditColumnsFollowConvention(owner, List.of(PUBLIC_SCHEMA)));
        }
    }

    /**
     * An empty probe list is rejected instead of passing vacuously.
     */
    @Test
    void rejectsAnEmptyProbeList() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            assertThrows(AssertionError.class,
                    () -> RoutineAssertions.assertUpdateTriggerRefreshesAuditColumns(
                            owner, "audited", List.of()));
            assertThrows(AssertionError.class,
                    () -> RoutineAssertions.assertUpdateTriggerRefreshesAuditColumns(owner, Map.of()));
            assertThrows(AssertionError.class,
                    () -> RoutineAssertions.assertUpdateTriggerRefreshesAuditColumns(
                            owner, Map.of("audited", List.of())));
        }
    }

    /**
     * A probe table with no row is rejected instead of passing vacuously.
     */
    @Test
    void rejectsAProbeTableWithoutRows() throws Exception {
        dsl.execute("""
                CREATE TABLE audited.empty_probe (
                    id integer,
                    created_at timestamptz NOT NULL DEFAULT now(),
                    updated_at timestamptz NOT NULL DEFAULT now()
                )""");
        try (Connection owner = openOwnerConnection()) {
            assertThrows(AssertionError.class,
                    () -> RoutineAssertions.assertUpdateTriggerRefreshesAuditColumns(
                            owner, "audited", List.of("empty_probe")));
        } finally {
            dsl.execute("DROP TABLE audited.empty_probe");
        }
    }

    /**
     * A schema with no PL/pgSQL routine is rejected instead of passing
     * vacuously.
     */
    @Test
    void rejectsASchemaWithoutPlpgsqlRoutines() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            AssertionError failure = assertThrows(AssertionError.class,
                    () -> RoutineAssertions.assertRoutinesPassPlpgsqlCheck(
                            owner, List.of(PUBLIC_SCHEMA), List.of()));
            org.junit.jupiter.api.Assertions.assertTrue(
                    failure.getMessage().contains("no PL/pgSQL routines"), failure.getMessage());
        }
    }

    /**
     * The whitelist-resource overload fails loudly when the resource is absent,
     * rather than NPE-ing later.
     */
    @Test
    void rejectsAMissingWhitelistResource() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            assertThrows(AssertionError.class, () -> RoutineAssertions.assertRoutinesPassPlpgsqlCheck(
                    owner, List.of("audited"), "no-such-whitelist.yml"));
        }
    }
}
