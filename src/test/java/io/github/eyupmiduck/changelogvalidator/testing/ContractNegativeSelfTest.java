package io.github.eyupmiduck.changelogvalidator.testing;

import io.github.eyupmiduck.changelogvalidator.JooqSqlUsageCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.engine.JupiterTestEngine;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.testkit.engine.EngineExecutionResults;
import org.junit.platform.testkit.engine.EngineTestKit;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves that contract classes fail on a deliberately bad fixture, not only on
 * a compliant one. Each nested subclass is a normal contract implementation;
 * only the fixture it points at is broken.
 */
class ContractNegativeSelfTest {

    private static ProjectProfile profile(String root, String changes) {
        PostgresTestBase.Configuration configuration = new PostgresTestBase.Configuration(
                "test", "test", "test", "test", "test",
                PostgresTestBase.DEFAULT_POSTGRES_IMAGE,
                root + "/db.changelog-master.xml",
                "databasechangelog", "databasechangeloglock", null, null);
        return ProjectProfile.builder(configuration)
                .managedSchemas(PostgresTestBase.PUBLIC_SCHEMA)
                .changelogRootResource(root)
                .changesRootResource(changes)
                .build();
    }

    private static void assertFails(Class<?> fixture, String messagePart) {
        EngineExecutionResults results = EngineTestKit.engine(new JupiterTestEngine())
                .selectors(DiscoverySelectors.selectClass(fixture))
                .execute();
        List<String> failures = results.testEvents().failed()
                .map(event -> event.getRequiredPayload(TestExecutionResult.class))
                .map(result -> result.getThrowable().map(Throwable::getMessage).orElse(""))
                .toList();
        assertTrue(!failures.isEmpty(), () -> fixture.getSimpleName() + " should fail; containers: "
                + results.containerEvents().failed().count());
        assertTrue(failures.stream().anyMatch(message -> message.contains(messagePart)),
                () -> fixture.getSimpleName() + " should fail with '" + messagePart + "', got: " + failures);
    }

    private static ProjectProfile schemaProfile(String... schemas) {
        return ProjectProfile.builder(RehearsalFixture.CONFIGURATION)
                .managedSchemas(schemas)
                .routineSchemas(schemas)
                .build();
    }

    /**
     * A changeset without its matching rollback file fails the layout contract.
     */
    @Test
    void layoutContractFailsOnAMissingRollback() {
        assertFails(BadLayoutContract.class, "changelog layout violations");
    }

    /**
     * A changeset whose id has no numeric prefix fails the naming contract.
     */
    @Test
    void namingContractFailsOnAnInvalidChangeSetId() {
        assertFails(BadNamingContract.class, "Invalidly named changeSets");
    }

    /**
     * A SQL file the changelog never references fails the orphan contract.
     */
    @Test
    void sqlFilesContractFailsOnAnOrphan() {
        assertFails(BadOrphanContract.class, "SQL files the changelog never reaches");
    }

    /**
     * A routine file that declares a different object than its path fails the
     * routine-file contract.
     */
    @Test
    void routineFileContractFailsOnAMismatchedDeclaration() {
        assertFails(BadRoutineFileContract.class, "routine file violations");
    }

    /**
     * A table without the shared {@code set_updated_at} trigger fails the
     * audit-column contract.
     */
    @Test
    void auditColumnsContractFailsOnAMissingTrigger() {
        assertFails(BadAuditColumnsContract.class, "audit-column convention");
    }

    /**
     * An uncommented table fails the comment contract.
     */
    @Test
    void commentContractFailsOnAnUncommentedObject() {
        assertFails(BadCommentContract.class, "objects without comments");
    }

    /**
     * A missing extension fails the extension contract.
     */
    @Test
    void extensionContractFailsOnAMissingExtension() {
        assertFails(BadExtensionContract.class, "extensions not available");
    }

    /**
     * A tracking table in an application schema fails the tracking-table
     * contract.
     */
    @Test
    void trackingTablesContractFailsOnAGenericTable() {
        assertFails(BadTrackingTablesContract.class, "generic liquibase.databasechangelog");
    }

    /**
     * A routine with no rollback DROP fails the rollback-signature contract.
     */
    @Test
    void rollbackSignatureContractFailsOnAMissingDrop() {
        assertFails(BadRollbackSignatureContract.class, "expected rollback DROP statements");
    }

    /**
     * An undocumented routine fails the documentation contract.
     */
    @Test
    void routineDocumentationContractFailsOnAMissingSection() {
        assertFails(BadRoutineDocumentationContract.class, "routines with no README section");
    }

    /**
     * An unexpected overload fails the signature contract.
     */
    @Test
    void routineSignatureContractFailsOnAnOverload() {
        assertFails(BadRoutineSignatureContract.class, "unexpected routine overloads");
    }

    /**
     * An unsafe definer search path fails the routine-security contract.
     */
    @Test
    void routineSecurityContractFailsOnAnUnsafeSearchPath() {
        assertFails(BadRoutineSecurityContract.class, "unsafe or missing search_path");
    }

    /**
     * A lower schema referencing a higher schema fails the schema-layering
     * contract.
     */
    @Test
    void schemaLayeringContractFailsOnAnUpwardReference() {
        assertFails(BadSchemaLayeringContract.class, "lower schemas reference higher schemas");
    }

    /**
     * Raw SQL against a generated schema fails the jOOQ usage contract.
     */
    @Test
    void jooqUsageContractFailsOnRawSqlAgainstAGeneratedSchema() {
        assertFails(BadJooqSqlUsageContract.class, "raw SQL targets generated objects");
    }

    /**
     * An allow-list entry that matches no raw-SQL violation fails the jOOQ usage
     * contract as stale.
     */
    @Test
    void jooqUsageContractFailsOnAStaleAllowListEntry() {
        assertFails(BadJooqStaleAllowListContract.class, "matched no raw-SQL violation");
    }

    /**
     * A {@code PUBLIC} grant on a managed schema fails the privilege contract.
     */
    @Test
    void privilegeContractFailsOnAPublicGrant() {
        assertFails(BadPrivilegeContract.class, "PUBLIC grant");
    }

    static class BadAuditColumnsContract extends AuditColumnsContract {

        private static final String SCHEMA = "negative_audit";

        @org.junit.jupiter.api.BeforeAll
        void createFixture() throws Exception {
            try (Connection owner = openOwnerConnection();
                 Statement statement = owner.createStatement()) {
                statement.execute("CREATE SCHEMA " + SCHEMA);
                statement.execute("CREATE TABLE " + SCHEMA + ".widget ("
                        + "id integer, created_at timestamptz NOT NULL DEFAULT now(),"
                        + "updated_at timestamptz NOT NULL DEFAULT now())");
            }
        }

        @Override
        protected ProjectProfile projectProfile() {
            return schemaProfile(SCHEMA);
        }

        @Override
        protected Collection<String> auditedSchemas() {
            return List.of(SCHEMA);
        }
    }

    static class BadCommentContract extends CommentContract {

        private static final String SCHEMA = "negative_comment";

        @org.junit.jupiter.api.BeforeAll
        void createFixture() throws Exception {
            try (Connection owner = openOwnerConnection();
                 Statement statement = owner.createStatement()) {
                statement.execute("CREATE SCHEMA " + SCHEMA);
                statement.execute("CREATE TABLE " + SCHEMA + ".widget (id integer)");
            }
        }

        @Override
        protected ProjectProfile projectProfile() {
            return schemaProfile(SCHEMA);
        }

        @Override
        protected Collection<String> commentedSchemas() {
            return List.of(SCHEMA);
        }
    }

    static class BadExtensionContract extends ExtensionContract {

        @Override
        protected ProjectProfile projectProfile() {
            return ProjectProfile.DEFAULT;
        }

        @Override
        protected List<String> extensions() {
            return List.of("definitely_missing_extension");
        }
    }

    static class BadTrackingTablesContract extends TrackingTablesContract {

        @Override
        protected ProjectProfile projectProfile() {
            return ProjectProfile.builder(RehearsalFixture.CONFIGURATION)
                    .managedSchemas(PostgresTestBase.PUBLIC_SCHEMA)
                    .applicationSchemas(PostgresTestBase.LIQUIBASE_SCHEMA)
                    .build();
        }
    }

    static class BadRollbackSignatureContract extends RollbackSignatureContract {

        private static final String SCHEMA = "negative_rollback";

        @org.junit.jupiter.api.BeforeAll
        void createFixture() throws Exception {
            try (Connection owner = openOwnerConnection();
                 Statement statement = owner.createStatement()) {
                statement.execute("CREATE SCHEMA " + SCHEMA);
                statement.execute("CREATE FUNCTION " + SCHEMA + ".f() RETURNS integer"
                        + " LANGUAGE sql AS 'SELECT 1'");
            }
        }

        @Override
        protected ProjectProfile projectProfile() {
            return schemaProfile(SCHEMA);
        }

        @Override
        protected Collection<String> rollbackDirectories() {
            return List.of();
        }
    }

    static class BadRoutineDocumentationContract extends RoutineDocumentationContract {

        private static final String SCHEMA = "negative_doc";

        private static final ProjectProfile PROFILE = ProjectProfile.builder(RehearsalFixture.CONFIGURATION)
                .managedSchemas(SCHEMA)
                .routineSchemas(SCHEMA)
                .changelogRootResource("testing/contracts/negative-documentation")
                .changesRootResource("testing/contracts/negative-documentation/changes")
                .build();

        @org.junit.jupiter.api.BeforeAll
        void createFixture() throws Exception {
            try (Connection owner = openOwnerConnection();
                 Statement statement = owner.createStatement()) {
                statement.execute("CREATE SCHEMA " + SCHEMA);
                statement.execute("CREATE FUNCTION " + SCHEMA + ".f() RETURNS integer"
                        + " LANGUAGE sql AS 'SELECT 1'");
            }
        }

        @Override
        protected ProjectProfile projectProfile() {
            return PROFILE;
        }
    }

    static class BadRoutineSignatureContract extends RoutineSignatureContract {

        private static final String SCHEMA = "negative_signature";

        @org.junit.jupiter.api.BeforeAll
        void createFixture() throws Exception {
            try (Connection owner = openOwnerConnection();
                 Statement statement = owner.createStatement()) {
                statement.execute("CREATE SCHEMA " + SCHEMA);
                statement.execute("CREATE FUNCTION " + SCHEMA + ".f(i integer) RETURNS integer"
                        + " LANGUAGE sql AS 'SELECT i'");
                statement.execute("CREATE FUNCTION " + SCHEMA + ".f(t text) RETURNS text"
                        + " LANGUAGE sql AS 'SELECT t'");
            }
        }

        @Override
        protected ProjectProfile projectProfile() {
            return schemaProfile(SCHEMA);
        }
    }

    static class BadRoutineSecurityContract extends RoutineSecurityContract {

        private static final String SCHEMA = "negative_security";

        @org.junit.jupiter.api.BeforeAll
        void createFixture() throws Exception {
            try (Connection owner = openOwnerConnection();
                 Statement statement = owner.createStatement()) {
                statement.execute("CREATE SCHEMA " + SCHEMA);
                statement.execute("CREATE FUNCTION " + SCHEMA + ".bad_definer() RETURNS integer"
                        + " LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog AS 'SELECT 1'");
            }
        }

        @Override
        protected ProjectProfile projectProfile() {
            return schemaProfile(SCHEMA);
        }

        @Override
        protected Set<String> allowedSecurityDefiners() {
            return Set.of(SCHEMA + ".bad_definer");
        }
    }

    static class BadSchemaLayeringContract extends SchemaLayeringContract {

        private static final String TOP = "negative_layering_top";
        private static final String BOTTOM = "negative_layering_bottom";

        @org.junit.jupiter.api.BeforeAll
        void createFixture() throws Exception {
            try (Connection owner = openOwnerConnection();
                 Statement statement = owner.createStatement()) {
                statement.execute("CREATE SCHEMA " + TOP);
                statement.execute("CREATE SCHEMA " + BOTTOM);
                statement.execute("CREATE FUNCTION " + TOP + ".top_fn() RETURNS integer"
                        + " LANGUAGE sql AS 'SELECT 1'");
                statement.execute("CREATE FUNCTION " + BOTTOM + ".bottom_fn() RETURNS integer"
                        + " LANGUAGE sql AS 'SELECT " + TOP + ".top_fn()'");
            }
        }

        @Override
        protected ProjectProfile projectProfile() {
            return ProjectProfile.builder(RehearsalFixture.CONFIGURATION)
                    .managedSchemas(TOP, BOTTOM)
                    .routineSchemas(TOP, BOTTOM)
                    .build();
        }

        @Override
        protected List<String> schemaLayers() {
            return List.of(TOP, BOTTOM);
        }
    }

    static class BadPrivilegeContract extends PrivilegeContract {

        private static final String SCHEMA = "negative_privilege";
        private static final String CALLER = "negative_privilege_caller";

        @org.junit.jupiter.api.BeforeAll
        void createFixture() throws Exception {
            String database = dsl.fetchOne("SELECT pg_catalog.current_database()").get(0, String.class);
            try (Connection admin = openAdminConnection(database);
                 Statement statement = admin.createStatement()) {
                statement.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '"
                        + CALLER + "') THEN CREATE ROLE " + CALLER + " NOLOGIN; END IF; END $$");
                statement.execute("CREATE SCHEMA " + SCHEMA);
                statement.execute("GRANT CREATE ON SCHEMA " + SCHEMA + " TO PUBLIC");
            }
            try (Connection owner = openOwnerConnection();
                 Statement statement = owner.createStatement()) {
                statement.execute("CREATE FUNCTION " + SCHEMA + ".f() RETURNS integer"
                        + " LANGUAGE sql AS 'SELECT 1'");
                statement.execute("REVOKE EXECUTE ON FUNCTION " + SCHEMA + ".f() FROM PUBLIC");
                statement.execute("GRANT EXECUTE ON FUNCTION " + SCHEMA + ".f() TO " + CALLER);
                statement.execute("CREATE DOMAIN " + SCHEMA + ".positive AS integer CHECK (VALUE > 0)");
                statement.execute("REVOKE USAGE ON DOMAIN " + SCHEMA + ".positive FROM PUBLIC");
                statement.execute("GRANT USAGE ON DOMAIN " + SCHEMA + ".positive TO " + CALLER);
            }
        }

        @Override
        protected ProjectProfile projectProfile() {
            return ProjectProfile.builder(RehearsalFixture.CONFIGURATION)
                    .managedSchemas(SCHEMA)
                    .routineSchemas(SCHEMA)
                    .callerRole(CALLER)
                    .build();
        }

        @Override
        protected Collection<TypeRef> applicationTypes() {
            return List.of(new TypeRef(SCHEMA, "positive"));
        }

        @Override
        protected String grantForwardResource() {
            return "testing/grants-objects-forward.sql";
        }

        @Override
        protected String grantRollbackResource() {
            return "testing/grants-objects-rollback.sql";
        }

        @Override
        protected boolean defaultPrivilegesExpected() {
            return false;
        }
    }

    static class BadLayoutContract extends ChangelogLayoutContract {

        @Override
        protected ProjectProfile projectProfile() {
            return profile("testing/contracts/bad-layout", "testing/contracts/bad-layout/changes");
        }
    }

    static class BadNamingContract extends ChangelogNamingContract {

        @Override
        protected ProjectProfile projectProfile() {
            return profile("testing/contracts/bad-naming", "testing/contracts/bad-naming/changes");
        }
    }

    static class BadOrphanContract extends ChangelogSqlFilesContract {

        @Override
        protected ProjectProfile projectProfile() {
            return profile("testing/contracts/bad-orphan", "testing/contracts/bad-orphan/changes");
        }
    }

    static class BadRoutineFileContract extends RoutineFileContract {

        @Override
        protected ProjectProfile projectProfile() {
            return profile("testing/contracts/bad-routine-files",
                    "testing/contracts/bad-routine-files");
        }
    }

    static class BadJooqSqlUsageContract extends JooqSqlUsageContract {

        @Override
        protected Path sourceRoot() {
            return Path.of("src", "test", "resources", "testing", "jooq-usage-bad");
        }
    }

    static class BadJooqStaleAllowListContract extends JooqSqlUsageContract {

        @Override
        protected Path sourceRoot() {
            return Path.of("src", "test", "resources", "testing", "jooq-usage-bad");
        }

        @Override
        protected Collection<JooqSqlUsageCheck.AllowedRawSql> allowedRawSql() {
            return List.of(
                    new JooqSqlUsageCheck.AllowedRawSql(
                            Path.of("BadFixture.java"), "public.migration_run", "matches"),
                    new JooqSqlUsageCheck.AllowedRawSql(
                            Path.of("BadFixture.java"), "never matches", "stale"));
        }
    }
}
