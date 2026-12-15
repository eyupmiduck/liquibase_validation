package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises {@link GrantAssertions} against a real PostgreSQL: the ACL
 * invariants over routines and types, and the grant/rollback parity check.
 *
 * <p>The objects are created in this class's private database rather than via
 * {@code installExtensions}, because the shared container prepares its template
 * once per JVM and only the first database test class's {@code installExtensions}
 * runs.
 */
class GrantAssertionsTest extends PostgresTestBase {

    /**
     * Creates a clean schema (revoked from PUBLIC and granted to a role), a leaky
     * schema (left with PUBLIC's defaults) and a routine the role cannot execute.
     */
    @BeforeAll
    void createGrantedObjects() throws Exception {
        String database = dsl.fetchOne("SELECT pg_catalog.current_database()").get(0, String.class);
        try (Connection admin = openAdminConnection(database);
             var statement = admin.createStatement()) {
            statement.execute("""
                    DO $$ BEGIN
                        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'checker') THEN
                            CREATE ROLE checker NOLOGIN;
                        END IF;
                    END $$""");

            statement.execute("CREATE SCHEMA grants_clean");
            statement.execute("CREATE FUNCTION grants_clean.f() RETURNS void LANGUAGE sql AS $$ SELECT NULL::void $$");
            statement.execute("REVOKE EXECUTE ON FUNCTION grants_clean.f() FROM public");
            statement.execute("GRANT EXECUTE ON FUNCTION grants_clean.f() TO checker");
            statement.execute("CREATE DOMAIN grants_clean.clean_domain AS text");
            statement.execute("REVOKE USAGE ON DOMAIN grants_clean.clean_domain FROM public");
            statement.execute("GRANT USAGE ON DOMAIN grants_clean.clean_domain TO checker");

            statement.execute("CREATE SCHEMA grants_leaky");
            statement.execute("GRANT CREATE ON SCHEMA grants_leaky TO public");
            statement.execute("CREATE FUNCTION grants_leaky.f() RETURNS void LANGUAGE sql AS $$ SELECT NULL::void $$");
            statement.execute("CREATE DOMAIN grants_leaky.leaky_domain AS text");
            statement.execute("CREATE TABLE grants_leaky.widget (id integer)");
            statement.execute("GRANT SELECT ON grants_leaky.widget TO public");
            statement.execute("CREATE SEQUENCE grants_leaky.widget_seq");
            statement.execute("GRANT USAGE ON SEQUENCE grants_leaky.widget_seq TO public");

            statement.execute("CREATE SCHEMA grants_missing");
            statement.execute("CREATE FUNCTION grants_missing.f() RETURNS void LANGUAGE sql AS $$ SELECT NULL::void $$");
            statement.execute("REVOKE EXECUTE ON FUNCTION grants_missing.f() FROM public");
        }
    }

    /**
     * The clean schema satisfies every invariant.
     */
    @Test
    void cleanSchemaPassesThePrivilegeAssertions() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            GrantAssertions.assertNoRoutineExecutableByPublic(owner, List.of("grants_clean"));
            GrantAssertions.assertRoleCanExecuteEveryCallableRoutine(owner, List.of("grants_clean"), "checker");
            GrantAssertions.assertTypeIsNotUsableByPublic(owner, "grants_clean", "clean_domain");
            GrantAssertions.assertRoleHasExplicitUsageOnType(owner, "grants_clean", "clean_domain", "checker");
            GrantAssertions.assertNoSchemaIsUsableByPublic(owner, List.of("grants_clean"));
            GrantAssertions.assertNoRelationIsUsableByPublic(owner, List.of("grants_clean"));
            GrantAssertions.assertNoSequenceIsUsableByPublic(owner, List.of("grants_clean"));
            GrantAssertions.assertNoTypeIsUsableByPublic(owner, List.of("grants_clean"));
        }
    }

    /**
     * A schema with {@code PUBLIC} {@code CREATE}, a table with {@code PUBLIC}
     * {@code SELECT} and a sequence with a {@code PUBLIC} grant are each
     * reported.
     */
    @Test
    void publicSchemaTableAndSequenceGrantsAreReported() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            assertThrows(AssertionError.class,
                    () -> GrantAssertions.assertNoSchemaIsUsableByPublic(owner, List.of("grants_leaky")));
            assertThrows(AssertionError.class,
                    () -> GrantAssertions.assertNoRelationIsUsableByPublic(owner, List.of("grants_leaky")));
            assertThrows(AssertionError.class,
                    () -> GrantAssertions.assertNoSequenceIsUsableByPublic(owner, List.of("grants_leaky")));
            assertThrows(AssertionError.class,
                    () -> GrantAssertions.assertNoTypeIsUsableByPublic(owner, List.of("grants_leaky")));
        }
    }

    /**
     * A routine or type left with PUBLIC's default privilege is reported.
     */
    @Test
    void publicExecutableRoutineAndTypeAreReported() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            assertThrows(AssertionError.class,
                    () -> GrantAssertions.assertNoRoutineExecutableByPublic(owner, List.of("grants_leaky")));
            assertThrows(AssertionError.class,
                    () -> GrantAssertions.assertTypeIsNotUsableByPublic(owner, "grants_leaky", "leaky_domain"));
        }
    }

    /**
     * A missing type is reported instead of making the public-usage check pass
     * vacuously.
     */
    @Test
    void missingTypeIsReported() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            assertThrows(AssertionError.class,
                    () -> GrantAssertions.assertTypeIsNotUsableByPublic(owner, "grants_clean", "missing_type"));
        }
    }

    /**
     * A routine the role cannot execute is reported.
     */
    @Test
    void routineTheRoleCannotExecuteIsReported() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            assertThrows(AssertionError.class, () -> GrantAssertions.assertRoleCanExecuteEveryCallableRoutine(
                    owner, List.of("grants_missing"), "checker"));
        }
    }

    /**
     * A rollback that mirrors the forward grants passes; one missing a function
     * is reported.
     */
    @Test
    void rollbackParityPassesWhenMirroredAndFailsWhenNot() throws Exception {
        GrantAssertions.assertGrantRollbackMirrors(
                "testing/grants-forward.sql", "app_caller", "testing/grants-rollback.sql");

        assertThrows(AssertionError.class, () -> GrantAssertions.assertGrantRollbackMirrors(
                "testing/grants-forward-extra.sql", "app_caller", "testing/grants-rollback-one.sql"));
        AssertionError publicFailure = assertThrows(AssertionError.class,
                () -> GrantAssertions.assertGrantRollbackMirrors(
                        "testing/grants-forward-both.sql", "app_caller",
                        "testing/grants-rollback-public-missing.sql"));
        assertTrue(publicFailure.getMessage().contains("PUBLIC"),
                () -> "the PUBLIC-restore branch should fail: " + publicFailure.getMessage());
        assertTrue(publicFailure.getMessage().contains("grants.b(integer)"),
                () -> "the missing entry should be grants.b: " + publicFailure.getMessage());
        GrantAssertions.assertGrantRollbackMirrors(
                "testing/grants-variants-forward.sql", "app_caller",
                "testing/grants-variants-rollback.sql");
        GrantAssertions.assertGrantRollbackMirrors(
                "testing/grants-objects-forward.sql", "app_caller",
                "testing/grants-objects-rollback.sql");
        GrantAssertions.assertGrantRollbackMirrors(
                "testing/grants-forward.sql", "app_caller",
                "testing/grants-rollback-no-public.sql", false);
        AssertionError unexpectedPublic = assertThrows(AssertionError.class,
                () -> GrantAssertions.assertGrantRollbackMirrors(
                        "testing/grants-forward.sql", "app_caller",
                        "testing/grants-rollback.sql", false));
        assertTrue(unexpectedPublic.getMessage().contains("PUBLIC"),
                () -> "the PUBLIC-wide restore should be rejected: " + unexpectedPublic.getMessage());

        AssertionError objectMissing = assertThrows(AssertionError.class,
                () -> GrantAssertions.assertGrantRollbackMirrors(
                        "testing/grants-objects-forward.sql", "app_caller",
                        "testing/grants-objects-rollback-missing.sql"));
        assertTrue(objectMissing.getMessage().contains("TABLE grants.widget"),
                () -> "the missing table grant should be reported: " + objectMissing.getMessage());
        AssertionError objectStale = assertThrows(AssertionError.class,
                () -> GrantAssertions.assertGrantRollbackMirrors(
                        "testing/grants-objects-forward.sql", "app_caller",
                        "testing/grants-objects-rollback-stale.sql"));
        assertTrue(objectStale.getMessage().contains("SCHEMA other"),
                () -> "the stale schema revoke should be reported: " + objectStale.getMessage());

        AssertionError stale = assertThrows(AssertionError.class,
                () -> GrantAssertions.assertGrantRollbackMirrors(
                        "testing/grants-forward-stale.sql", "app_caller",
                        "testing/grants-rollback-stale.sql"));
        assertTrue(stale.getMessage().contains("stale"),
                () -> "the stale-rollback branch should fail: " + stale.getMessage());
        assertTrue(stale.getMessage().contains("grants.b(integer)"),
                () -> "the stale entry should be grants.b: " + stale.getMessage());
    }
}
