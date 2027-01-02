package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link CatalogSnapshot} against a real PostgreSQL: it captures the
 * expected dictionary objects with their definition and comment, leaves
 * extension-owned objects out, and dumps a capture to a file tree.
 *
 * <p>The tests drive their own scratch database, created as the container
 * superuser, so the container's migrated template is untouched.
 */
class CatalogSnapshotTest extends PostgresTestBase {

    private static final String FIXTURE = "fixture";
    private static final List<String> FIXTURE_SQL = List.of(
            "CREATE SCHEMA " + FIXTURE,
            "CREATE DOMAIN " + FIXTURE + ".positive_int AS integer CHECK (VALUE > 0)",
            "CREATE TYPE " + FIXTURE + ".color AS ENUM ('red', 'green')",
            "CREATE TYPE " + FIXTURE + ".pair AS (a integer, b text)",
            "CREATE TABLE " + FIXTURE + ".widget ("
                    + "id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY, "
                    + "name text NOT NULL DEFAULT 'x', "
                    + "shade " + FIXTURE + ".color, "
                    + "amount " + FIXTURE + ".positive_int)",
            "CREATE INDEX widget_name_idx ON " + FIXTURE + ".widget (name)",
            "CREATE SEQUENCE " + FIXTURE + ".widget_seq",
            "CREATE FUNCTION " + FIXTURE + ".bump(i integer) RETURNS integer "
                    + "LANGUAGE sql IMMUTABLE AS 'SELECT i + 1'",
            "CREATE FUNCTION " + FIXTURE + ".bump(s text) RETURNS text "
                    + "LANGUAGE sql IMMUTABLE AS 'SELECT s || ''!'''",
            "CREATE FUNCTION " + FIXTURE + ".touch() RETURNS trigger LANGUAGE plpgsql AS "
                    + "$$ BEGIN NEW.name := coalesce(NEW.name, 't'); RETURN NEW; END $$",
            "CREATE TRIGGER widget_touch BEFORE UPDATE ON " + FIXTURE + ".widget "
                    + "FOR EACH ROW EXECUTE FUNCTION " + FIXTURE + ".touch()",
            "COMMENT ON TABLE " + FIXTURE + ".widget IS 'fixture table'",
            "COMMENT ON COLUMN " + FIXTURE + ".widget.name IS 'fixture column'");
    private Connection scratch;
    private String scratchDatabase;

    private static void assertChanged(Map<String, String> before, Map<String, String> after, String key) {
        assertTrue(after.containsKey(key), () -> "missing " + key + " in " + after.keySet());
        assertNotEquals(before.get(key), after.get(key), () -> "expected " + key + " to change");
    }

    /**
     * Creates a scratch database with a fixture schema and its objects.
     */
    @BeforeEach
    void createScratchDatabase() throws SQLException {
        scratchDatabase = "catalog_" + Integer.toUnsignedString(UUID.randomUUID().hashCode(), 16);
        createDatabase(scratchDatabase);
        scratch = openAdminConnection(scratchDatabase);
        try (Statement statement = scratch.createStatement()) {
            for (String sql : FIXTURE_SQL) {
                statement.execute(sql);
            }
        }
    }

    /**
     * Drops the scratch database.
     */
    @AfterEach
    void dropScratchDatabase() throws SQLException {
        if (scratch != null) {
            scratch.close();
        }
        if (scratchDatabase != null) {
            dropDatabase(scratchDatabase);
        }
    }

    /**
     * Every fixture object kind is captured under its {@code kind/name} key.
     */
    @Test
    void capturesEachObjectKind() {
        Map<String, String> snapshot = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        assertTrue(snapshot.containsKey("schema/" + FIXTURE), snapshot.keySet().toString());
        assertTrue(snapshot.containsKey("relation/fixture.widget"));
        assertTrue(snapshot.containsKey("column/fixture.widget.name"));
        assertTrue(snapshot.containsKey("constraint/fixture.widget.widget_pkey"));
        assertTrue(snapshot.containsKey("index/fixture.widget_name_idx"));
        assertTrue(snapshot.containsKey("sequence/fixture.widget_seq"));
        assertTrue(snapshot.containsKey("domain/fixture.positive_int"));
        assertTrue(snapshot.containsKey("type/fixture.color"));
        assertTrue(snapshot.containsKey("type/fixture.pair"));
        assertTrue(snapshot.containsKey("function/fixture.bump(integer)"));
        assertTrue(snapshot.containsKey("function/fixture.bump(text)"));
        assertTrue(snapshot.containsKey("function/fixture.touch()"));
        assertTrue(snapshot.containsKey("trigger/fixture.widget.widget_touch"));
    }

    /**
     * An overloaded routine gets one entry per signature, keyed by argument
     * types, so the two overloads cannot collide or depend on their order.
     */
    @Test
    void keysOverloadsByArgumentTypes() {
        Map<String, String> snapshot = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        assertEquals(2, snapshot.keySet().stream()
                .filter(key -> key.startsWith("function/fixture.bump(")).count());
        assertFalse(snapshot.get("function/fixture.bump(integer)")
                .equals(snapshot.get("function/fixture.bump(text)")));
    }

    /**
     * A definition and a comment are part of the captured document.
     */
    @Test
    void capturesDefinitionsAndComments() {
        Map<String, String> snapshot = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        assertTrue(snapshot.get("relation/fixture.widget").contains("fixture table"));
        assertTrue(snapshot.get("column/fixture.widget.name").contains("fixture column"));
        assertTrue(snapshot.get("function/fixture.bump(integer)").contains("integer"));
        assertTrue(snapshot.get("constraint/fixture.widget.widget_pkey").contains("PRIMARY KEY"));
    }

    /**
     * A default-privilege change is part of the capture, including a global
     * entry with no schema.
     */
    @Test
    void capturesDefaultPrivileges() throws SQLException {
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("ALTER DEFAULT PRIVILEGES REVOKE USAGE ON TYPES FROM PUBLIC");
            statement.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA " + FIXTURE
                    + " GRANT USAGE ON TYPES TO PUBLIC");
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        CatalogSnapshot.Report report = CatalogSnapshot.compare(before, after);
        assertTrue(report.unexpected().stream()
                        .anyMatch(key -> key.startsWith("default_acl/") && key.endsWith("/" + FIXTURE + "/T")),
                report.unexpected().toString());
        assertTrue(report.unexpected().stream()
                        .anyMatch(key -> key.startsWith("default_acl/") && key.endsWith("/global/T")),
                report.unexpected().toString());
    }

    /**
     * An enum type ACL is captured, so a PUBLIC grant or revoke cannot differ
     * silently.
     */
    @Test
    void capturesTypeAcls() throws SQLException {
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("REVOKE USAGE ON TYPE " + FIXTURE + ".color FROM PUBLIC");
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        assertChanged(before, after, "type/" + FIXTURE + ".color");
    }

    /**
     * A table row type's ACL is captured, because a grant on the row type does
     * not appear on the relation's ACL.
     */
    @Test
    void capturesTableRowTypeAcls() throws SQLException {
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("REVOKE USAGE ON TYPE " + FIXTURE + ".widget FROM PUBLIC");
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        assertChanged(before, after, "type/" + FIXTURE + ".widget");
    }

    /**
     * A column-level grant is captured, not just the relation ACL.
     */
    @Test
    void capturesColumnAcls() throws SQLException {
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("GRANT SELECT (name) ON " + FIXTURE + ".widget TO PUBLIC");
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        assertChanged(before, after, "column/" + FIXTURE + ".widget.name");
    }

    /**
     * Row-level-security enablement and the replica identity are captured on the
     * relation.
     */
    @Test
    void capturesRowSecurityAndReplicaIdentity() throws SQLException {
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("ALTER TABLE " + FIXTURE + ".widget ENABLE ROW LEVEL SECURITY");
            statement.execute("ALTER TABLE " + FIXTURE + ".widget REPLICA IDENTITY FULL");
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        assertChanged(before, after, "relation/" + FIXTURE + ".widget");
        assertTrue(after.get("relation/" + FIXTURE + ".widget").contains("\"row_security\": true"),
                after.get("relation/" + FIXTURE + ".widget"));
        assertTrue(after.get("relation/" + FIXTURE + ".widget").contains("\"replica_identity\": \"f\""),
                after.get("relation/" + FIXTURE + ".widget"));
    }

    /**
     * A row-level-security policy is captured as its own object.
     */
    @Test
    void capturesPolicies() throws SQLException {
        try (Statement statement = scratch.createStatement()) {
            statement.execute("ALTER TABLE " + FIXTURE + ".widget ENABLE ROW LEVEL SECURITY");
            statement.execute("CREATE POLICY widget_public_read ON " + FIXTURE + ".widget "
                    + "FOR SELECT TO PUBLIC USING (true)");
        }
        Map<String, String> snapshot = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        String key = "policy/" + FIXTURE + ".widget.widget_public_read";
        assertTrue(snapshot.containsKey(key), snapshot.keySet().toString());
        assertTrue(snapshot.get(key).contains("\"roles\""), snapshot.get(key));
        assertTrue(snapshot.get(key).contains("\"PUBLIC\""), snapshot.get(key));
    }

    /**
     * A NOT NULL column renamed on PostgreSQL 18 keeps its old constraint name,
     * while a fresh build generates a new one. The snapshot must key the
     * constraint by table and column, so the two schemas still compare equal.
     */
    @Test
    void renamedNotNullColumnComparesEqualOnPostgres18() throws SQLException {
        String freshDatabase = "catalog_fresh_" + Integer.toUnsignedString(UUID.randomUUID().hashCode(), 16);
        String schema = "rename_fixture";
        try (Statement statement = scratch.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("CREATE TABLE " + schema + ".renamed (a integer NOT NULL)");
            statement.execute("ALTER TABLE " + schema + ".renamed RENAME COLUMN a TO b");
        }
        createDatabase(freshDatabase);
        try (Connection fresh = openAdminConnection(freshDatabase);
             Statement statement = fresh.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("CREATE TABLE " + schema + ".renamed (b integer NOT NULL)");
        }
        try (Connection fresh = openAdminConnection(freshDatabase)) {
            Map<String, String> renamed = CatalogSnapshot.capture(scratch, List.of(schema));
            Map<String, String> built = CatalogSnapshot.capture(fresh, List.of(schema));

            CatalogSnapshot.assertEquivalent(CatalogSnapshot.compare(built, renamed));
        } finally {
            dropDatabase(freshDatabase);
        }
    }

    /**
     * Extension-owned objects (for example {@code citext}'s functions) are not
     * captured, even though they live in the captured {@code public} schema.
     */
    @Test
    void excludesExtensionOwnedObjects() throws SQLException {
        try (Statement statement = scratch.createStatement()) {
            statement.execute("CREATE EXTENSION IF NOT EXISTS citext");
        }

        Map<String, String> snapshot = CatalogSnapshot.capture(scratch, List.of(FIXTURE, "public"));

        assertFalse(snapshot.keySet().stream().anyMatch(key -> key.startsWith("function/public.citext")),
                () -> "extension-owned functions should be excluded: " + snapshot.keySet());
        assertTrue(snapshot.containsKey("extension/citext"), snapshot.keySet().toString());
    }

    /**
     * The capture is dumped one file per object, so two captures can be compared
     * with a directory diff.
     */
    @Test
    void dumpsOneFilePerObject(@TempDir Path root) throws IOException {
        Map<String, String> snapshot = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        CatalogSnapshot.dump(snapshot, root);

        Path relation = root.resolve("relation/fixture.widget.json");
        assertTrue(Files.isRegularFile(relation), relation.toString());
        assertEquals(snapshot.get("relation/fixture.widget"), Files.readString(relation).strip());
        assertTrue(Files.isRegularFile(root.resolve("function/fixture.bump/(integer).json")));
    }

    /**
     * Reformatting a PL/pgSQL function or procedure body without changing its
     * logic compares equivalent while the captured raw definitions differ.
     */
    @Test
    void formattingOnlyRoutineDifferencesCompareEquivalent() throws SQLException {
        try (Statement statement = scratch.createStatement()) {
            statement.execute("""
                    CREATE FUNCTION fixture.reformatted(i integer) RETURNS integer
                    LANGUAGE plpgsql AS $function$
                    DECLARE
                        l_value integer := i;
                    BEGIN
                        RETURN l_value + 1;
                    END
                    $function$
                    """);
            statement.execute("""
                    CREATE PROCEDURE fixture.reformatted_proc(i integer)
                    LANGUAGE plpgsql AS $procedure$
                    BEGIN
                        PERFORM i + 1;
                    END
                    $procedure$
                    """);
        }
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("""
                    CREATE OR REPLACE FUNCTION fixture.reformatted(i integer) RETURNS integer
                    LANGUAGE plpgsql AS $function$
                    DECLARE
                    \tl_value integer := i;
                    BEGIN
                    RETURN l_value
                         + 1;
                    END
                    $function$
                    """);
            statement.execute("""
                    CREATE OR REPLACE PROCEDURE fixture.reformatted_proc(i integer)
                    LANGUAGE plpgsql AS $procedure$
                    BEGIN
                    PERFORM i
                         + 1;
                    END
                    $procedure$
                    """);
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        String functionKey = "function/fixture.reformatted(integer)";
        String procedureKey = "function/fixture.reformatted_proc(integer)";
        assertNotEquals(before.get(functionKey), after.get(functionKey));
        assertNotEquals(before.get(procedureKey), after.get(procedureKey));
        assertTrue(before.get(functionKey).contains("$function$"), before.get(functionKey));
        assertTrue(before.get(procedureKey).contains("$procedure$"), before.get(procedureKey));
        CatalogSnapshot.Report report = CatalogSnapshot.compare(before, after);
        assertTrue(report.equivalent(), () -> report.describe(20));
    }

    /**
     * Reformatting whitespace around a PL/pgSQL range separator compares
     * equivalent, while the captured raw definitions still differ.
     */
    @Test
    void formattingOnlyLoopRangeDifferencesCompareEquivalent() throws SQLException {
        try (Statement statement = scratch.createStatement()) {
            statement.execute("""
                    CREATE FUNCTION fixture.range_loop(i integer) RETURNS integer
                    LANGUAGE plpgsql AS $function$
                    DECLARE
                        l_total integer := 0;
                    BEGIN
                        FOR l_index IN 1..3 LOOP
                            l_total := l_total + l_index;
                        END LOOP;
                        RETURN l_total + i;
                    END
                    $function$
                    """);
        }
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("""
                    CREATE OR REPLACE FUNCTION fixture.range_loop(i integer) RETURNS integer
                    LANGUAGE plpgsql AS $function$
                    DECLARE
                        l_total integer := 0;
                    BEGIN
                        FOR l_index IN 1 .. 3 LOOP
                            l_total := l_total + l_index;
                        END LOOP;
                        RETURN l_total + i;
                    END
                    $function$
                    """);
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        String key = "function/fixture.range_loop(integer)";
        assertNotEquals(before.get(key), after.get(key));
        CatalogSnapshot.Report report = CatalogSnapshot.compare(before, after);
        assertTrue(report.equivalent(), () -> report.describe(20));
    }

    /**
     * Two databases whose routine bodies differ only in formatting compare
     * equivalent, mirroring a fresh build against an upgraded database whose
     * whitespace-only edit was skipped by Liquibase.
     */
    @Test
    void formattingOnlyRoutineDriftBetweenDatabasesComparesEquivalent() throws SQLException {
        String freshDatabase = "catalog_formatting_fresh_"
                + Integer.toUnsignedString(UUID.randomUUID().hashCode(), 16);
        String schema = "formatting_fixture";
        try (Statement statement = scratch.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("""
                    CREATE FUNCTION formatting_fixture.f(i integer) RETURNS integer
                    LANGUAGE plpgsql AS $function$
                    BEGIN
                        RETURN i + 1;
                    END
                    $function$
                    """);
        }
        createDatabase(freshDatabase);
        try {
            try (Connection fresh = openAdminConnection(freshDatabase);
                 Statement statement = fresh.createStatement()) {
                statement.execute("CREATE SCHEMA " + schema);
                statement.execute("""
                        CREATE FUNCTION formatting_fixture.f(i integer) RETURNS integer
                        LANGUAGE plpgsql AS $function$
                        BEGIN
                        RETURN i
                            + 1;
                        END
                        $function$
                        """);
            }
            Map<String, String> upgraded = CatalogSnapshot.capture(scratch, List.of(schema));
            try (Connection fresh = openAdminConnection(freshDatabase)) {
                Map<String, String> built = CatalogSnapshot.capture(fresh, List.of(schema));
                String key = "function/formatting_fixture.f(integer)";
                assertNotEquals(upgraded.get(key), built.get(key));
                CatalogSnapshot.Report report = CatalogSnapshot.compare(built, upgraded);
                assertTrue(report.equivalent(), () -> report.describe(20));
            }
        } finally {
            dropDatabase(freshDatabase);
        }
    }

    /**
     * A semantic routine change is still reported as a changed function.
     */
    @Test
    void semanticRoutineChangeIsReported() throws SQLException {
        try (Statement statement = scratch.createStatement()) {
            statement.execute("""
                    CREATE FUNCTION fixture.semantic(i integer) RETURNS integer
                    LANGUAGE sql AS $function$SELECT i + 1$function$
                    """);
        }
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("""
                    CREATE OR REPLACE FUNCTION fixture.semantic(i integer) RETURNS integer
                    LANGUAGE sql AS $function$SELECT i + 2$function$
                    """);
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        String key = "function/fixture.semantic(integer)";
        CatalogSnapshot.Report report = CatalogSnapshot.compare(before, after);
        assertEquals(Set.of(key), report.changed().keySet(), () -> report.describe(20));
        assertEquals(before.get(key), report.changed().get(key).expected());
        assertEquals(after.get(key), report.changed().get(key).actual());
    }

    /**
     * A whitespace change inside a routine's string literal is still reported.
     */
    @Test
    void literalWhitespaceChangeInRoutineIsReported() throws SQLException {
        try (Statement statement = scratch.createStatement()) {
            statement.execute("""
                    CREATE FUNCTION fixture.literal() RETURNS text
                    LANGUAGE plpgsql AS $function$
                    BEGIN
                        RETURN 'a b';
                    END
                    $function$
                    """);
        }
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("""
                    CREATE OR REPLACE FUNCTION fixture.literal() RETURNS text
                    LANGUAGE plpgsql AS $function$
                    BEGIN
                        RETURN 'ab';
                    END
                    $function$
                    """);
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        CatalogSnapshot.Report report = CatalogSnapshot.compare(before, after);
        assertEquals(Set.of("function/fixture.literal()"), report.changed().keySet(),
                () -> report.describe(20));
    }

    /**
     * A semantic view-definition change is still reported.
     */
    @Test
    void semanticViewDefinitionChangeIsReported() throws SQLException {
        try (Statement statement = scratch.createStatement()) {
            statement.execute("CREATE VIEW fixture.numbers AS SELECT id, id + 1 AS next FROM fixture.widget");
        }
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("CREATE OR REPLACE VIEW fixture.numbers AS SELECT id, id + 2 AS next FROM fixture.widget");
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        CatalogSnapshot.Report report = CatalogSnapshot.compare(before, after);
        assertEquals(Set.of("relation/fixture.numbers"), report.changed().keySet(),
                () -> report.describe(20));
    }

    /**
     * Materialising PostgreSQL's default owner or PUBLIC grants with an
     * explicit REVOKE/GRANT round trip compares equal to the original NULL ACL.
     */
    @Test
    void normalizesExplicitDefaultAcls() throws SQLException {
        Map<String, String> before = CatalogSnapshot.capture(scratch, List.of(FIXTURE));
        try (Statement statement = scratch.createStatement()) {
            statement.execute("GRANT ALL ON SCHEMA " + FIXTURE + " TO CURRENT_USER");
            statement.execute("GRANT ALL ON TABLE " + FIXTURE + ".widget TO CURRENT_USER");
            statement.execute("GRANT ALL ON SEQUENCE " + FIXTURE + ".widget_seq TO CURRENT_USER");
            statement.execute("REVOKE EXECUTE ON FUNCTION " + FIXTURE + ".bump(integer) FROM PUBLIC");
            statement.execute("GRANT EXECUTE ON FUNCTION " + FIXTURE + ".bump(integer) TO PUBLIC");
            statement.execute("REVOKE USAGE ON TYPE " + FIXTURE + ".color FROM PUBLIC");
            statement.execute("GRANT USAGE ON TYPE " + FIXTURE + ".color TO PUBLIC");
            statement.execute("REVOKE USAGE ON DOMAIN " + FIXTURE + ".positive_int FROM PUBLIC");
            statement.execute("GRANT USAGE ON DOMAIN " + FIXTURE + ".positive_int TO PUBLIC");
        }
        Map<String, String> after = CatalogSnapshot.capture(scratch, List.of(FIXTURE));

        CatalogSnapshot.Report report = CatalogSnapshot.compare(before, after);
        assertTrue(report.equivalent(), () -> report.describe(20));
    }

}
