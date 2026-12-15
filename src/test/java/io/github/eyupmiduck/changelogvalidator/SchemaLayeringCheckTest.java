package io.github.eyupmiduck.changelogvalidator;

import io.github.eyupmiduck.changelogvalidator.testing.PostgresTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link SchemaLayeringCheck} against a live catalog: a lower schema may
 * reference a lower one, but not a higher one, and the allow-list and
 * non-vacuity reporting behave as documented.
 */
class SchemaLayeringCheckTest extends PostgresTestBase {

    private static final String TOP = "layering_top";
    private static final String MID = "layering_mid";
    private static final String BOTTOM = "layering_bottom";
    private static final String EMPTY = "layering_empty";

    private static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /**
     * Recreates four schemas with a compliant three-layer dependency:
     * {@code top -> mid -> bottom}, and an empty schema for the non-vacuity
     * check.
     *
     * @throws Exception if the fixture cannot be created
     */
    @BeforeEach
    void createFixture() throws Exception {
        String database = dsl.fetchOne("SELECT pg_catalog.current_database()").get(0, String.class);
        try (Connection admin = openAdminConnection(database);
             Statement statement = admin.createStatement()) {
            for (String schema : List.of(TOP, MID, BOTTOM, EMPTY)) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                statement.execute("CREATE SCHEMA " + schema + " AUTHORIZATION "
                        + quote(configuration().ownerUser()));
            }
        }
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE DOMAIN " + TOP + ".top_domain AS text");
            statement.execute("CREATE FUNCTION " + BOTTOM + ".bottom_fn() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT 1'");
            statement.execute("CREATE FUNCTION " + MID + ".mid_fn() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT " + BOTTOM + ".bottom_fn()'");
            statement.execute("CREATE FUNCTION " + TOP + ".top_fn() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT " + MID + ".mid_fn()'");
        }
    }

    private SchemaLayeringCheck.Report inspect(Set<SchemaLayeringCheck.Reference> allowed) throws SQLException {
        try (Connection owner = openOwnerConnection()) {
            return SchemaLayeringCheck.inspect(owner, List.of(TOP, MID, BOTTOM), allowed);
        }
    }

    /**
     * A lower schema may reference a lower one; the fixture has no violation.
     */
    @Test
    void acceptsReferencesToLowerSchemas() throws SQLException {
        SchemaLayeringCheck.Report report = inspect(Set.of());

        assertEquals(List.of(), report.unexpected(), report.unexpected().toString());
        assertEquals(List.of(), report.staleAllowList(), report.staleAllowList().toString());
        assertEquals(Set.of(), report.emptySchemas());
        assertEquals(3, report.routines());
    }

    /**
     * A body reference from a lower schema to a higher one is reported.
     */
    @Test
    void reportsALowerSchemaThatReferencesAHigherSchema() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".bad() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT " + TOP + ".top_fn()'");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertEquals(List.of(new SchemaLayeringCheck.Reference(BOTTOM, "bad", TOP, "top_fn")),
                report.unexpected());
    }

    /**
     * A signature type from a higher schema is a reference too.
     */
    @Test
    void reportsAHigherSchemaReferenceInASignature() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".bad_signature(i_value "
                    + TOP + ".top_domain) RETURNS integer LANGUAGE sql AS 'SELECT 1'");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertEquals(1, report.unexpected().size(), report.unexpected().toString());
        SchemaLayeringCheck.Reference reference = report.unexpected().getFirst();
        assertEquals(BOTTOM, reference.fromSchema());
        assertEquals("bad_signature", reference.fromRoutine());
        assertEquals(TOP, reference.toSchema());
        assertEquals("top_domain", reference.toObject());
    }

    /**
     * A schema name in a string literal or a comment is not a reference.
     */
    @Test
    void ignoresSchemaMentionsInStringsAndComments() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".harmless() RETURNS text"
                    + " LANGUAGE sql AS $$ SELECT '" + TOP + ".top_fn'::text /* "
                    + TOP + ".top_fn */ $$");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertEquals(List.of(), report.unexpected(), report.unexpected().toString());
    }

    /**
     * A quoted schema and object identifier is still a reference.
     */
    @Test
    void reportsAQuotedHigherSchemaReference() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".bad_quoted() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT \"" + TOP + "\".\"top_fn\"()'");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertEquals(List.of(new SchemaLayeringCheck.Reference(BOTTOM, "bad_quoted", TOP, "top_fn")),
                report.unexpected());
    }

    /**
     * A SQL-standard body ({@code BEGIN ATOMIC}) stores no {@code prosrc} text,
     * but its dependency is recorded in {@code pg_depend}, so the upward
     * reference is still reported.
     */
    @Test
    void reportsASqlStandardBodyDependency() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".atomic_body() RETURNS integer"
                    + " LANGUAGE sql BEGIN ATOMIC SELECT " + TOP + ".top_fn(); END");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertTrue(report.unexpected().stream()
                        .anyMatch(reference -> reference.fromSchema().equals(BOTTOM)
                                && reference.toSchema().equals(TOP)),
                report.unexpected().toString());
    }

    /**
     * A trigger on a lower-schema table that runs a higher-schema function is
     * reported through {@code pg_depend}, although the trigger text is not a
     * routine body.
     */
    @Test
    void reportsATriggerRunningAHigherSchemaFunction() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE TABLE " + BOTTOM + ".trigger_table (id integer)");
            statement.execute("CREATE FUNCTION " + TOP + ".touch() RETURNS trigger LANGUAGE plpgsql AS $$"
                    + " BEGIN RETURN NEW; END; $$");
            statement.execute("CREATE TRIGGER trigger_table_touch BEFORE UPDATE ON "
                    + BOTTOM + ".trigger_table FOR EACH ROW EXECUTE FUNCTION " + TOP + ".touch()");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertTrue(report.unexpected().stream()
                        .anyMatch(reference -> reference.fromSchema().equals(BOTTOM)
                                && reference.toSchema().equals(TOP)
                                && "touch".equals(reference.toObject())),
                report.unexpected().toString());
    }

    /**
     * A column default in a lower schema that calls a higher-schema function is
     * reported through {@code pg_depend}.
     */
    @Test
    void reportsAColumnDefaultCallingAHigherSchemaFunction() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + TOP + ".next_id() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT 1'");
            statement.execute("CREATE TABLE " + BOTTOM + ".default_table"
                    + " (id integer DEFAULT " + TOP + ".next_id())");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertTrue(report.unexpected().stream()
                        .anyMatch(reference -> reference.fromSchema().equals(BOTTOM)
                                && reference.toSchema().equals(TOP)
                                && reference.fromRoutine().contains("default_table")),
                report.unexpected().toString());
    }

    /**
     * A routine whose pinned {@code search_path} names a higher schema is
     * reported even when its body has no explicit reference.
     */
    @Test
    void reportsAPinnedSearchPathNamingAHigherSchema() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".path_user() RETURNS integer"
                    + " LANGUAGE sql SET search_path = " + TOP + ", pg_catalog AS 'SELECT 1'");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertTrue(report.unexpected().stream()
                        .anyMatch(reference -> reference.fromSchema().equals(BOTTOM)
                                && "path_user".equals(reference.fromRoutine())
                                && reference.toSchema().equals(TOP)
                                && reference.toObject() == null),
                report.unexpected().toString());
    }

    /**
     * A quoted schema identifier compares exactly: {@code "LAYERING_TOP"} is a
     * different schema from {@code layering_top}, so it is not a reference to it.
     */
    @Test
    void doesNotMatchAQuotedSchemaWithDifferentCase() throws SQLException {
        String database = dsl.fetchOne("SELECT pg_catalog.current_database()").get(0, String.class);
        String mixedCase = "LAYERING_TOP";
        try (Connection admin = openAdminConnection(database);
             Statement statement = admin.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + quote(mixedCase) + " CASCADE");
            statement.execute("CREATE SCHEMA " + quote(mixedCase) + " AUTHORIZATION "
                    + quote(configuration().ownerUser()));
        }
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + quote(mixedCase) + ".top_fn() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT 1'");
            statement.execute("CREATE FUNCTION " + BOTTOM + ".bad_case() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT " + quote(mixedCase) + ".top_fn()'");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertEquals(List.of(), report.unexpected(), report.unexpected().toString());
    }

    /**
     * An unquoted object name folds to lower case, like the catalog name, so an
     * allow-list entry written with the catalog name matches.
     */
    @Test
    void foldsAnUnquotedObjectNameToLowerCase() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".bad_object_case() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT " + TOP + ".TOP_FN()'");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertEquals(List.of(new SchemaLayeringCheck.Reference(BOTTOM, "bad_object_case", TOP, "top_fn")),
                report.unexpected());
    }

    /**
     * Extension-owned routines do not make a schema non-empty, because the scan
     * cannot see them.
     */
    @Test
    void excludesExtensionOwnedRoutinesFromTheObjectCount() throws SQLException {
        String database = dsl.fetchOne("SELECT pg_catalog.current_database()").get(0, String.class);
        String extensionSchema = "layering_extension";
        try (Connection admin = openAdminConnection(database);
             Statement statement = admin.createStatement()) {
            statement.execute("DROP EXTENSION IF EXISTS intagg CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS " + extensionSchema + " CASCADE");
            statement.execute("CREATE SCHEMA " + extensionSchema + " AUTHORIZATION "
                    + quote(configuration().ownerUser()));
            statement.execute("CREATE EXTENSION intagg SCHEMA " + extensionSchema);
        }

        try (Connection owner = openOwnerConnection()) {
            SchemaLayeringCheck.Report report = SchemaLayeringCheck.inspect(
                    owner, List.of(TOP, MID, BOTTOM, extensionSchema), Set.of());
            assertEquals(0, report.routinesBySchema().get(extensionSchema));
            assertEquals(Set.of(extensionSchema), report.emptySchemas(),
                    () -> "extension-owned routines must not count: " + report.objectsBySchema());
        }
    }

    /**
     * An allow-list entry suppresses a known exception and is not stale.
     */
    @Test
    void suppressesAnAllowedReference() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".bad() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT " + TOP + ".top_fn()'");
        }

        SchemaLayeringCheck.Reference allowed =
                new SchemaLayeringCheck.Reference(BOTTOM, "bad", TOP, "top_fn");
        SchemaLayeringCheck.Report report = inspect(Set.of(allowed));
        assertEquals(List.of(), report.unexpected(), report.unexpected().toString());
        assertEquals(List.of(), report.staleAllowList(), report.staleAllowList().toString());
    }

    /**
     * An allow-list entry with no object matches any object in the schema.
     */
    @Test
    void suppressesAnyObjectInAnAllowedSchema() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".bad() RETURNS integer"
                    + " LANGUAGE sql AS 'SELECT " + TOP + ".top_fn()'");
        }

        SchemaLayeringCheck.Reference allowed =
                new SchemaLayeringCheck.Reference(BOTTOM, "bad", TOP, null);
        SchemaLayeringCheck.Report report = inspect(Set.of(allowed));
        assertEquals(List.of(), report.unexpected(), report.unexpected().toString());
        assertEquals(List.of(), report.staleAllowList(), report.staleAllowList().toString());
    }

    /**
     * An allow-list entry that matches no reference is stale.
     */
    @Test
    void reportsAStaleAllowListEntry() throws SQLException {
        SchemaLayeringCheck.Reference stale =
                new SchemaLayeringCheck.Reference(BOTTOM, "does_not_exist", TOP, "top_fn");
        SchemaLayeringCheck.Report report = inspect(Set.of(stale));

        assertEquals(List.of(stale), report.staleAllowList());
    }

    /**
     * A quoted search_path element with different case does not name the
     * lower-case configured schema.
     */
    @Test
    void doesNotMatchAQuotedSearchPathSchemaWithDifferentCase() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + BOTTOM + ".path_quoted_case() RETURNS integer"
                    + " LANGUAGE sql SET search_path = \"LAYERING_TOP\", pg_catalog AS 'SELECT 1'");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertTrue(report.unexpected().stream()
                        .noneMatch(reference -> "path_quoted_case".equals(reference.fromRoutine())),
                report.unexpected().toString());
    }

    /**
     * A CHECK constraint in a lower schema that calls a higher-schema function
     * is reported through {@code pg_depend}.
     */
    @Test
    void reportsACheckConstraintCallingAHigherSchemaFunction() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE FUNCTION " + TOP + ".allowed_value(integer) RETURNS boolean"
                    + " LANGUAGE sql IMMUTABLE AS 'SELECT $1 > 0'");
            statement.execute("CREATE TABLE " + BOTTOM + ".constraint_table"
                    + " (id integer CONSTRAINT id_allowed CHECK (" + TOP + ".allowed_value(id)))");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertTrue(report.unexpected().stream()
                        .anyMatch(reference -> reference.fromSchema().equals(BOTTOM)
                                && reference.fromRoutine().startsWith("constraint_table")
                                && reference.toSchema().equals(TOP)
                                && "allowed_value".equals(reference.toObject())),
                report.unexpected().toString());
    }

    /**
     * A view in a lower schema that calls a higher-schema function is reported
     * through {@code pg_depend}.
     */
    @Test
    void reportsAViewCallingAHigherSchemaFunction() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE VIEW " + BOTTOM + ".view_using_top AS SELECT "
                    + TOP + ".top_fn() AS value");
        }

        SchemaLayeringCheck.Report report = inspect(Set.of());
        assertTrue(report.unexpected().stream()
                        .anyMatch(reference -> reference.fromSchema().equals(BOTTOM)
                                && "view_using_top".equals(reference.fromRoutine())
                                && reference.toSchema().equals(TOP)
                                && "top_fn".equals(reference.toObject())),
                report.unexpected().toString());
    }

    /**
     * A configured schema with no routine, relation or type is reported, so a
     * misspelled schema cannot pass vacuously.
     */
    @Test
    void reportsAnEmptySchema() throws SQLException {
        try (Connection owner = openOwnerConnection()) {
            SchemaLayeringCheck.Report report = SchemaLayeringCheck.inspect(
                    owner, List.of(TOP, MID, BOTTOM, EMPTY), Set.of());
            assertEquals(Set.of(EMPTY), report.emptySchemas());
        }
    }

    /**
     * A schema with only a relation is not empty, even with no routine.
     */
    @Test
    void acceptsASchemaWithOnlyARelation() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("CREATE TABLE " + EMPTY + ".empty_table (id integer)");
        }

        try (Connection owner = openOwnerConnection()) {
            SchemaLayeringCheck.Report report = SchemaLayeringCheck.inspect(
                    owner, List.of(TOP, MID, BOTTOM, EMPTY), Set.of());
            assertEquals(Set.of(), report.emptySchemas());
        }
    }

    /**
     * The schema list must not be empty or contain duplicates.
     */
    @Test
    void rejectsAnInvalidSchemaList() throws SQLException {
        try (Connection owner = openOwnerConnection()) {
            assertThrows(IllegalArgumentException.class,
                    () -> SchemaLayeringCheck.inspect(owner, List.of(), Set.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> SchemaLayeringCheck.inspect(owner, List.of(TOP, TOP), Set.of()));
        }
    }

    /**
     * A reference's required values must be non-blank; only the object may be
     * null.
     */
    @Test
    void rejectsAnInvalidReference() {
        assertThrows(IllegalArgumentException.class,
                () -> new SchemaLayeringCheck.Reference("", "routine", "schema", null));
        assertThrows(IllegalArgumentException.class,
                () -> new SchemaLayeringCheck.Reference("from", "", "schema", null));
        assertThrows(IllegalArgumentException.class,
                () -> new SchemaLayeringCheck.Reference("from", "routine", "", null));
        assertThrows(IllegalArgumentException.class,
                () -> new SchemaLayeringCheck.Reference("from", "routine", "schema", " "));
    }

    /**
     * The required arguments are not null.
     */
    @Test
    void rejectsNullArguments() throws SQLException {
        try (Connection owner = openOwnerConnection()) {
            assertThrows(NullPointerException.class,
                    () -> SchemaLayeringCheck.inspect(null, List.of(TOP), Set.of()));
            assertThrows(NullPointerException.class,
                    () -> SchemaLayeringCheck.inspect(owner, null, Set.of()));
            assertThrows(NullPointerException.class,
                    () -> SchemaLayeringCheck.inspect(owner, List.of(TOP), null));
        }
    }
}
