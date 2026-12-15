package io.github.eyupmiduck.changelogvalidator.testing;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reusable assertions over the caller grants of a migrated database and over the
 * parity between a grant changeset and its rollback, so consumers share one
 * implementation instead of copying the ACL queries and the rollback-parity
 * regexes.
 *
 * <p>The privilege helpers take an open connection to the migrated database; the
 * schema, role and type names are supplied by the consumer.
 */
public final class GrantAssertions {

    private GrantAssertions() {
    }

    /**
     * Asserts that no routine (function or procedure) in {@code schemas} keeps
     * PostgreSQL's default {@code PUBLIC} execute privilege: every routine must
     * have an explicit ACL without an entry granting {@code EXECUTE} to
     * {@code PUBLIC}.
     *
     * @param connection an open connection to the migrated database
     * @param schemas    the schemas whose routines are checked
     * @throws SQLException if the catalog cannot be read
     */
    public static void assertNoRoutineExecutableByPublic(Connection connection, Collection<String> schemas)
            throws SQLException {
        String sql = """
                SELECT n.nspname || '.' || p.proname AS routine
                FROM pg_catalog.pg_proc AS p
                JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                WHERE n.nspname IN (%s)
                  AND p.prokind IN ('f', 'p')
                  AND (
                      p.proacl IS NULL
                      OR EXISTS (
                          SELECT 1
                          FROM pg_catalog.aclexplode(p.proacl) AS a
                          WHERE a.privilege_type = 'EXECUTE' AND a.grantee = 0
                      )
                  )
                ORDER BY 1
                """.formatted(placeholders(schemas.size()));
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, schemas);
            Set<String> offenders = new LinkedHashSet<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    offenders.add(rows.getString(1));
                }
            }
            assertTrue(offenders.isEmpty(),
                    () -> "routines executable by PUBLIC: " + offenders);
        }
    }

    /**
     * Asserts that no schema in {@code schemas} grants any privilege to
     * {@code PUBLIC}, including {@code CREATE} or {@code USAGE}.
     *
     * @param connection an open connection to the migrated database
     * @param schemas    the schemas whose ACLs are checked
     * @throws SQLException if the catalog cannot be read
     */
    public static void assertNoSchemaIsUsableByPublic(Connection connection, Collection<String> schemas)
            throws SQLException {
        assertNoPublicAcl(connection, schemas, "schema",
                "SELECT n.nspname || ' (' || a.privilege_type || ')' "
                        + "FROM pg_catalog.pg_namespace AS n "
                        + "CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) AS a "
                        + "WHERE n.nspname IN (%s) AND n.nspacl IS NOT NULL "
                        + "AND a.grantee = 0 ORDER BY 1",
                "schemas with a PUBLIC grant");
    }

    /**
     * Asserts that no relation (table, partitioned table, view, materialized view
     * or foreign table) in {@code schemas} grants any privilege to {@code PUBLIC}.
     *
     * @param connection an open connection to the migrated database
     * @param schemas    the schemas whose relation ACLs are checked
     * @throws SQLException if the catalog cannot be read
     */
    public static void assertNoRelationIsUsableByPublic(Connection connection, Collection<String> schemas)
            throws SQLException {
        assertNoPublicAcl(connection, schemas, "relation",
                "SELECT n.nspname || '.' || c.relname || ' (' || a.privilege_type || ')' "
                        + "FROM pg_catalog.pg_class AS c "
                        + "JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace "
                        + "CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) AS a "
                        + "WHERE n.nspname IN (%s) AND c.relkind IN ('r', 'p', 'v', 'm', 'f') "
                        + "AND c.relacl IS NOT NULL AND a.grantee = 0 ORDER BY 1",
                "relations with a PUBLIC grant");
    }

    /**
     * Asserts that no sequence in {@code schemas} grants any privilege to
     * {@code PUBLIC}.
     *
     * @param connection an open connection to the migrated database
     * @param schemas    the schemas whose sequence ACLs are checked
     * @throws SQLException if the catalog cannot be read
     */
    public static void assertNoSequenceIsUsableByPublic(Connection connection, Collection<String> schemas)
            throws SQLException {
        assertNoPublicAcl(connection, schemas, "sequence",
                "SELECT n.nspname || '.' || c.relname || ' (' || a.privilege_type || ')' "
                        + "FROM pg_catalog.pg_class AS c "
                        + "JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace "
                        + "CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) AS a "
                        + "WHERE n.nspname IN (%s) AND c.relkind = 'S' "
                        + "AND c.relacl IS NOT NULL AND a.grantee = 0 ORDER BY 1",
                "sequences with a PUBLIC grant");
    }

    /**
     * Asserts that every non-array type in {@code schemas} has an explicit ACL
     * without a {@code PUBLIC} {@code USAGE} entry. A type with no ACL inherits
     * PostgreSQL's default {@code PUBLIC} usage, so it is reported too.
     *
     * @param connection an open connection to the migrated database
     * @param schemas    the schemas whose types are checked
     * @throws SQLException if the catalog cannot be read
     */
    public static void assertNoTypeIsUsableByPublic(Connection connection, Collection<String> schemas)
            throws SQLException {
        String sql = """
                SELECT n.nspname || '.' || t.typname
                FROM pg_catalog.pg_type AS t
                JOIN pg_catalog.pg_namespace AS n ON n.oid = t.typnamespace
                WHERE n.nspname IN (%s)
                  AND t.typcategory <> 'A'
                  AND t.typtype <> 'p'
                  AND NOT EXISTS (
                      SELECT 1
                      FROM pg_catalog.pg_depend AS d
                      WHERE d.classid = 'pg_catalog.pg_type'::pg_catalog.regclass
                        AND d.objid = t.oid
                        AND d.deptype = 'e'
                  )
                  AND (
                      t.typacl IS NULL
                      OR EXISTS (
                          SELECT 1
                          FROM pg_catalog.aclexplode(t.typacl) AS a
                          WHERE a.privilege_type = 'USAGE' AND a.grantee = 0
                      )
                  )
                ORDER BY 1
                """.formatted(placeholders(schemas.size()));
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, schemas);
            Set<String> offenders = new LinkedHashSet<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    offenders.add(rows.getString(1));
                }
            }
            assertTrue(offenders.isEmpty(),
                    () -> "types usable by PUBLIC by default: " + offenders);
        }
    }

    private static void assertNoPublicAcl(Connection connection, Collection<String> schemas,
                                          String kind, String sql, String message) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql.formatted(placeholders(schemas.size())))) {
            bind(statement, schemas);
            Set<String> offenders = new LinkedHashSet<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    offenders.add(rows.getString(1));
                }
            }
            assertTrue(offenders.isEmpty(), () -> kind + " " + message + ": " + offenders);
        }
    }

    /**
     * Asserts that {@code role} can execute every callable routine (every routine
     * except a trigger function) in {@code schemas}.
     *
     * @param connection an open connection to the migrated database
     * @param schemas    the schemas whose routines are checked
     * @param role       the role that should be able to execute them
     * @throws SQLException if the catalog cannot be read
     */
    public static void assertRoleCanExecuteEveryCallableRoutine(Connection connection, Collection<String> schemas,
                                                                String role) throws SQLException {
        String sql = """
                SELECT count(*)::int AS not_executable
                FROM pg_catalog.pg_proc AS p
                JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                WHERE n.nspname IN (%s)
                  AND p.prokind IN ('f', 'p')
                  AND (p.prokind = 'p' OR p.prorettype <> 'trigger'::pg_catalog.regtype)
                  AND NOT pg_catalog.has_function_privilege(?, p.oid, 'EXECUTE')
                """.formatted(placeholders(schemas.size()));
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            // The schema placeholders come first in the statement; the role is the
            // last parameter.
            bind(statement, schemas, 1);
            statement.setString(schemas.size() + 1, role);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                int notExecutable = rows.getInt(1);
                assertTrue(notExecutable == 0,
                        () -> notExecutable + " callable routine(s) " + role + " cannot execute");
            }
        }
    }

    /**
     * Asserts that a type or domain does not retain PostgreSQL's default
     * {@code PUBLIC} usage privilege.
     *
     * @param connection an open connection to the migrated database
     * @param schema     the type's schema
     * @param type       the type name
     * @throws SQLException if the catalog cannot be read
     */
    public static void assertTypeIsNotUsableByPublic(Connection connection, String schema, String type)
            throws SQLException {
        assertTypeExists(connection, schema, type);
        String sql = """
                SELECT count(*)::int AS usable_by_public
                FROM pg_catalog.pg_type AS t
                JOIN pg_catalog.pg_namespace AS n ON n.oid = t.typnamespace
                WHERE n.nspname = ? AND t.typname = ?
                  AND (
                      t.typacl IS NULL
                      OR EXISTS (
                          SELECT 1
                          FROM pg_catalog.aclexplode(t.typacl) AS a
                          WHERE a.privilege_type = 'USAGE' AND a.grantee = 0
                      )
                  )
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, type);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                int usable = rows.getInt(1);
                assertTrue(usable == 0,
                        () -> schema + "." + type + " is usable by PUBLIC by default");
            }
        }
    }

    /**
     * Fails when a type does not exist, so a typo cannot make the public-usage
     * assertion pass vacuously.
     */
    private static void assertTypeExists(Connection connection, String schema, String type) throws SQLException {
        String sql = """
                SELECT EXISTS (
                    SELECT 1
                    FROM pg_catalog.pg_type AS t
                    JOIN pg_catalog.pg_namespace AS n ON n.oid = t.typnamespace
                    WHERE n.nspname = ? AND t.typname = ?
                )
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, type);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                assertTrue(rows.getBoolean(1), () -> "type not found: " + schema + "." + type);
            }
        }
    }

    /**
     * Asserts that {@code role} has an explicit {@code USAGE} grant on a type or
     * domain, checked on the ACL (not via {@code has_type_privilege}, which would
     * also accept the default {@code PUBLIC} grant).
     *
     * @param connection an open connection to the migrated database
     * @param schema     the type's schema
     * @param type       the type name
     * @param role       the role that should hold the explicit grant
     * @throws SQLException if the catalog cannot be read
     */
    public static void assertRoleHasExplicitUsageOnType(Connection connection, String schema, String type, String role)
            throws SQLException {
        String sql = """
                SELECT EXISTS (
                    SELECT 1
                    FROM pg_catalog.pg_type AS t
                    JOIN pg_catalog.pg_namespace AS n ON n.oid = t.typnamespace
                    CROSS JOIN LATERAL pg_catalog.aclexplode(coalesce(t.typacl, '{}'::pg_catalog.aclitem[])) AS a
                    WHERE n.nspname = ? AND t.typname = ?
                      AND a.privilege_type = 'USAGE'
                      AND a.grantee = (SELECT r.oid FROM pg_catalog.pg_roles AS r WHERE r.rolname = ?)
                )
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, type);
            statement.setString(3, role);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                assertTrue(rows.getBoolean(1),
                        () -> role + " should have an explicit USAGE grant on " + schema + "." + type);
            }
        }
    }

    /**
     * Asserts that the rollback of a grant changeset mirrors the forward grants:
     * every function the forward grants to {@code callerRole} is revoked from the
     * caller in the rollback, and every function whose {@code PUBLIC} execute the
     * forward revokes has its {@code PUBLIC} grant restored. Both files are read
     * as classpath resources, normalised to single spaces, so a signature change
     * cannot leave the rollback referencing a stale function.
     *
     * @param forwardResource  the forward grant script classpath resource
     * @param callerRole       the role the forward grants to
     * @param rollbackResource the rollback script classpath resource
     * @throws IOException if a resource cannot be read
     */
    public static void assertGrantRollbackMirrors(String forwardResource, String callerRole,
                                                  String rollbackResource) throws IOException {
        assertGrantRollbackMirrors(forwardResource, callerRole, rollbackResource, true);
    }

    /**
     * Like {@link #assertGrantRollbackMirrors(String, String, String)}, with an
     * explicit choice whether a forward {@code REVOKE ... FROM public} on a
     * routine must be restored by the rollback. Projects that revoke PUBLIC
     * through database-wide default privileges before creating routines keep the
     * routines revoked on rollback, so they pass {@code false}.
     *
     * @param forwardResource         the forward grant script classpath resource
     * @param callerRole              the role the forward grants to
     * @param rollbackResource        the rollback grant script classpath resource
     * @param restoreRoutinePublic    whether the rollback must restore PUBLIC
     *                                routine EXECUTE grants
     * @throws IOException if a resource cannot be read
     */
    public static void assertGrantRollbackMirrors(String forwardResource, String callerRole,
                                                  String rollbackResource, boolean restoreRoutinePublic)
            throws IOException {
        String caller = Pattern.quote(callerRole);
        assertMirrors(forwardResource,
                "GRANT EXECUTE ON (?:FUNCTION|PROCEDURE)\\s+(.*?)\\s+TO " + caller + ";",
                rollbackResource,
                "REVOKE EXECUTE ON (?:FUNCTION|PROCEDURE)\\s+(.*?)\\s+FROM " + caller + ";",
                "every function granted to " + callerRole + " should be revoked in the rollback",
                "the rollback revokes a function that the forward does not grant to " + callerRole);
        if (restoreRoutinePublic) {
            assertMirrors(forwardResource,
                    "REVOKE EXECUTE ON (?:FUNCTION|PROCEDURE)\\s+(.*?)\\s+FROM public;",
                    rollbackResource,
                    "GRANT EXECUTE ON (?:FUNCTION|PROCEDURE)\\s+(.*?)\\s+TO public;",
                    "every function revoked from PUBLIC should have its PUBLIC grant restored",
                    "the rollback grants PUBLIC a function that the forward does not revoke");
        } else {
            Set<String> restored = extract(rollbackResource,
                    "GRANT EXECUTE ON (?:FUNCTION|PROCEDURE)\\s+(.*?)\\s+TO public;");
            assertTrue(restored.isEmpty(),
                    () -> "the rollback restores PUBLIC EXECUTE on routines that default privileges keep revoked: "
                            + restored);
        }
        assertObjectGrantsMirrored(forwardResource, callerRole, rollbackResource);
    }

    /**
     * Checks the non-routine caller grants: schema, type/domain, table and
     * sequence privileges. A forward grant to the caller must be covered by a
     * rollback revoke of the same privilege (or {@code ALL}) on the same object.
     * A rollback revoke must also be covered by a forward grant or forward
     * {@code REVOKE ALL} on that object, so a stale revoke is reported.
     */
    private static void assertObjectGrantsMirrored(String forwardResource, String callerRole,
                                                   String rollbackResource) throws IOException {
        Map<String, Map<String, Boolean>> forwardGrants = objectPrivileges(
                forwardResource, "GRANT", callerRole);
        Map<String, Map<String, Boolean>> forwardRevokes = objectPrivileges(
                forwardResource, "REVOKE", callerRole);
        Map<String, Map<String, Boolean>> rollbackRevokes = objectPrivileges(
                rollbackResource, "REVOKE", callerRole);

        Set<String> missing = new LinkedHashSet<>();
        forwardGrants.forEach((object, privileges) -> privileges.forEach((privilege, all) -> {
            if (!covers(rollbackRevokes.get(object), privilege)) {
                missing.add(object + " (" + privilege + ")");
            }
        }));
        assertTrue(missing.isEmpty(),
                () -> "every object privilege granted to " + callerRole + " should be revoked in the rollback"
                        + "; missing: " + missing);

        Set<String> stale = new LinkedHashSet<>();
        rollbackRevokes.forEach((object, privileges) -> privileges.forEach((privilege, all) -> {
            if (!covers(forwardGrants.get(object), privilege)
                    && !covers(forwardRevokes.get(object), privilege)) {
                stale.add(object + " (" + privilege + ")");
            }
        }));
        assertTrue(stale.isEmpty(),
                () -> "the rollback revokes an object privilege that the forward does not grant to "
                        + callerRole + "; stale: " + stale);
    }

    private static boolean covers(Map<String, Boolean> privileges, String privilege) {
        return privileges != null
                && (Boolean.TRUE.equals(privileges.get("ALL")) || privileges.containsKey(privilege));
    }

    /**
     * Parses {@code action} statements for {@code role} into object ->
     * privilege -> is-{@code ALL} maps. Function and procedure signatures are
     * left to the routine-specific check.
     */
    private static Map<String, Map<String, Boolean>> objectPrivileges(String resource, String action,
                                                                      String role) throws IOException {
        Pattern pattern = Pattern.compile(
                "\\b" + action + "\\s+([A-Za-z, ]+?)\\s+ON\\s+"
                        + "(?:(TABLE|SEQUENCE|TYPE|DOMAIN|SCHEMA)\\s+)?"
                        + "(\\S+)\\s+(?:TO|FROM)\\s+(" + Pattern.quote(role) + ")\\s*;",
                Pattern.CASE_INSENSITIVE);
        Matcher matcher = pattern.matcher(read(resource));
        Map<String, Map<String, Boolean>> objects = new LinkedHashMap<>();
        while (matcher.find()) {
            String kind = matcher.group(2) == null ? "TABLE" : matcher.group(2).toUpperCase(Locale.ROOT);
            if ("DOMAIN".equals(kind)) {
                kind = "TYPE";
            }
            String object = kind + " " + matcher.group(3).toLowerCase(Locale.ROOT);
            Set<String> privileges = Arrays.stream(matcher.group(1).split(","))
                    .map(String::trim)
                    .filter(value -> !value.isEmpty())
                    .map(value -> value.toUpperCase(Locale.ROOT))
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            for (String privilege : privileges) {
                objects.computeIfAbsent(object, key -> new LinkedHashMap<>())
                        .merge(privilege, "ALL".equals(privilege), Boolean::logicalOr);
            }
        }
        return objects;
    }

    private static void assertMirrors(String forwardResource, String forwardRegex,
                                      String rollbackResource, String rollbackRegex,
                                      String missingMessage, String staleMessage)
            throws IOException {
        Set<String> forward = extract(forwardResource, forwardRegex);
        Set<String> rollback = extract(rollbackResource, rollbackRegex);

        Set<String> missing = new LinkedHashSet<>(forward);
        missing.removeAll(rollback);
        assertTrue(missing.isEmpty(), () -> missingMessage + "; missing: " + missing);

        Set<String> stale = new LinkedHashSet<>(rollback);
        stale.removeAll(forward);
        assertTrue(stale.isEmpty(), () -> staleMessage + "; stale: " + stale);

        assertFalse(forward.isEmpty(), () -> "no matches for " + forwardRegex + " in " + forwardResource);
    }

    private static Set<String> extract(String resource, String regex) throws IOException {
        Set<String> signatures = new LinkedHashSet<>();
        Matcher matcher = Pattern.compile(regex, Pattern.DOTALL | Pattern.CASE_INSENSITIVE).matcher(read(resource));
        while (matcher.find()) {
            signatures.add(matcher.group(1).replaceAll("\\s+", " ").trim());
        }
        return signatures;
    }

    private static String read(String resource) throws IOException {
        return TestResources.read(resource);
    }

    private static String placeholders(int count) {
        return java.util.stream.IntStream.range(0, count)
                .mapToObj(i -> "?")
                .reduce((a, b) -> a + ", " + b)
                .orElseThrow(() -> new IllegalArgumentException("no schemas"));
    }

    private static void bind(PreparedStatement statement, Collection<String> values) throws SQLException {
        bind(statement, values, 1);
    }

    private static void bind(PreparedStatement statement, Collection<String> values, int firstIndex)
            throws SQLException {
        int index = firstIndex;
        for (String value : values) {
            statement.setString(index++, value);
        }
    }
}
