package io.github.eyupmiduck.changelogvalidator;

import io.github.eyupmiduck.changelogvalidator.testing.PostgresTestBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises {@link PlpgsqlCheck} against a real PostgreSQL with the
 * {@code plpgsql_check} extension installed (built into the image with the
 * Debian package).
 */
class PlpgsqlCheckTest {

    private static GenericContainer<?> postgres;
    private static Connection connection;

    /**
     * The Debian base image to build the plpgsql_check image on: the tag of the
     * {@code postgres.image} the tests run against, with any variant suffix
     * removed (for example {@code 19rc1-alpine} to {@code 19rc1}). The
     * {@code -alpine} tag the other tests use has no {@code plpgsql_check}
     * package, so the base is the matching Debian image.
     */
    private static String baseImage() {
        return "postgres:" + baseTag();
    }

    private static String baseTag() {
        return baseTag(System.getProperty(
                PostgresTestBase.POSTGRES_IMAGE_PROPERTY, PostgresTestBase.DEFAULT_POSTGRES_IMAGE));
    }

    /**
     * Returns the version tag of an image reference such as {@code
     * postgres:19rc1-alpine} or {@code postgres:19rc1-alpine@sha256:...}, with
     * any variant suffix removed. A digest is not part of the tag.
     */
    static String baseTag(String image) {
        int digest = image.indexOf('@');
        String withoutDigest = digest < 0 ? image : image.substring(0, digest);
        int slash = withoutDigest.lastIndexOf('/');
        int colon = withoutDigest.lastIndexOf(':');
        String tag = colon > slash ? withoutDigest.substring(colon + 1) : "latest";
        int suffix = tag.indexOf('-');
        return suffix < 0 ? tag : tag.substring(0, suffix);
    }

    /**
     * The major version, used for the Debian package name; a pre-release tag
     * such as {@code 19rc1} yields {@code 19}.
     */
    private static String majorVersion() {
        String tag = baseTag();
        int end = 0;
        while (end < tag.length() && Character.isDigit(tag.charAt(end))) {
            end++;
        }
        return tag.substring(0, end);
    }

    @BeforeAll
    static void startDatabase() throws Exception {
        postgres = new GenericContainer<>(new ImageFromDockerfile()
                .withDockerfileFromBuilder(builder -> builder
                        .from(baseImage())
                        .run("apt-get update"
                                + " && apt-get install -y --no-install-recommends postgresql-"
                                + majorVersion() + "-plpgsql-check"
                                + " && rm -rf /var/lib/apt/lists/*")
                        .build()))
                .withEnv("POSTGRES_PASSWORD", "test")
                .withEnv("POSTGRES_DB", "test")
                .withExposedPorts(5432);
        postgres.start();

        connection = openConnection();
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE EXTENSION plpgsql_check");
            statement.execute("CREATE SCHEMA checked");
            statement.execute("CREATE SCHEMA checked_fatal");
            statement.execute("""
                    CREATE FUNCTION checked.clean() RETURNS integer LANGUAGE plpgsql IMMUTABLE
                    SET search_path = pg_catalog, pg_temp AS $$
                    BEGIN
                        RETURN 1;
                    END;
                    $$""");
            statement.execute("""
                    CREATE FUNCTION checked.warned() RETURNS integer LANGUAGE plpgsql AS $$
                    BEGIN
                        RETURN missing_column + 1;
                    END;
                    $$""");
            // The option would suppress every warning in this body. It must not
            // be honoured, because that would bypass the fail-closed allow-list.
            statement.execute("""
                    CREATE FUNCTION checked.incomment_suppressed() RETURNS integer LANGUAGE plpgsql AS $$
                    -- @plpgsql_check_options: without_warnings
                    BEGIN
                        RETURN missing_column + 1;
                    END;
                    $$""");
            // The pragma can disable the analyser from inside the body; it is
            // reported instead of silently muting a finding.
            statement.execute("""
                    CREATE FUNCTION checked.pragma_suppressed() RETURNS integer LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM plpgsql_check_pragma('disable:check');
                        RETURN missing_column + 1;
                    END;
                    $$""");
            // A non-PL/pgSQL function must be skipped, not checked.
            statement.execute("CREATE FUNCTION checked.sql_language() RETURNS integer LANGUAGE sql AS $$ SELECT 1 $$");
            statement.execute("""
                    CREATE PROCEDURE checked.broken_procedure() LANGUAGE plpgsql AS $$
                    DECLARE l_x integer;
                    BEGIN
                        SELECT missing_column INTO l_x FROM pg_class;
                    END;
                    $$""");
            // A trigger function is analysed through the relation it is
            // attached to; an unattached one has no relation to analyse.
            statement.execute("CREATE TABLE checked.audited(id integer, updated_at timestamptz)");
            statement.execute("CREATE TABLE checked.audited_broken(id integer, updated_at timestamptz)");
            statement.execute("""
                    CREATE FUNCTION checked.trigger_clean() RETURNS trigger LANGUAGE plpgsql
                    SET search_path = pg_catalog, pg_temp AS $$
                    BEGIN
                        NEW.updated_at := pg_catalog.now();
                        RETURN NEW;
                    END;
                    $$""");
            statement.execute("""
                    CREATE FUNCTION checked.trigger_warned() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        NEW.updated_at := missing_column;
                        RETURN NEW;
                    END;
                    $$""");
            statement.execute("""
                    CREATE FUNCTION checked.trigger_unattached() RETURNS trigger LANGUAGE plpgsql
                    SET search_path = pg_catalog, pg_temp AS $$
                    BEGIN
                        NEW.updated_at := pg_catalog.now();
                        RETURN NEW;
                    END;
                    $$""");
            statement.execute("""
                    CREATE TRIGGER audited_set_updated_at
                        BEFORE UPDATE ON checked.audited
                        FOR EACH ROW EXECUTE FUNCTION checked.trigger_clean()
                    """);
            statement.execute("""
                    CREATE TRIGGER audited_broken_set_updated_at
                        BEFORE UPDATE ON checked.audited_broken
                        FOR EACH ROW EXECUTE FUNCTION checked.trigger_warned()
                    """);
            // check_function_bodies is normally on, which rejects these bodies at
            // CREATE time; disable it so plpgsql_check has to analyse them.
            statement.execute("SET check_function_bodies = off");
            // A body that does not compile is a fatal error: plpgsql_check
            // reports it as a row with no line and no statement.
            statement.execute("""
                    CREATE FUNCTION checked_fatal.uncompilable() RETURNS void LANGUAGE plpgsql AS $$
                    this is not valid plpgsql
                    $$""");
            // An unattached trigger function cannot be analysed, but must not be
            // silent: its body is broken, which this check has to surface.
            statement.execute("""
                    CREATE FUNCTION checked.trigger_unattached_broken() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        NEW.updatd_at := pg_catalog.now();
                        RETURN NEW;
                    END;
                    $$""");
            // Two independent errors: fatal_errors => true stops after the
            // first, so collecting both proves it is off.
            statement.execute("""
                    CREATE FUNCTION checked_fatal.multiple_errors() RETURNS void LANGUAGE plpgsql AS $$
                    DECLARE l_value integer;
                    BEGIN
                        SELECT missing_column INTO l_value FROM pg_class;
                        PERFORM another_missing_column;
                    END;
                    $$""");
            statement.execute("SET check_function_bodies = on");
        }
    }

    /**
     * Connects to the container, retrying while PostgreSQL is still starting up
     * (the port is listening before it accepts connections).
     */
    private static Connection openConnection() throws Exception {
        String url = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/test";
        SQLException failure = null;
        for (int attempt = 0; attempt < 30; attempt++) {
            try {
                return DriverManager.getConnection(url, "postgres", "test");
            } catch (SQLException e) {
                failure = e;
                Thread.sleep(1000);
            }
        }
        throw failure;
    }

    @AfterAll
    static void stopDatabase() throws Exception {
        if (connection != null) {
            connection.close();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    private static ByteArrayInputStream stream(String yaml) {
        return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * findFindings reports the warned function and not the clean or non-PL/pgSQL
     * functions.
     */
    @Test
    void findsWarnings() throws Exception {
        List<PlpgsqlCheck.Finding> findings = PlpgsqlCheck.findFindings(connection, List.of("checked"));

        assertTrue(findings.stream().anyMatch(finding -> finding.function().equals("warned")));
        assertTrue(findings.stream().noneMatch(finding -> finding.function().equals("clean")
                || finding.function().equals("sql_language")));
    }

    /**
     * findFindings reports a broken procedure, not only broken functions.
     */
    @Test
    void findsWarningsInProcedures() throws Exception {
        List<PlpgsqlCheck.Finding> findings = PlpgsqlCheck.findFindings(connection, List.of("checked"));

        assertTrue(findings.stream().anyMatch(finding -> finding.function().equals("broken_procedure")),
                () -> "expected a finding for broken_procedure; got: " + findings);
    }

    /**
     * A trigger function is analysed through its trigger relation, so its
     * findings are reported and a clean one produces none.
     */
    @Test
    void analysesAttachedTriggerFunctions() throws Exception {
        List<PlpgsqlCheck.Finding> findings = PlpgsqlCheck.findFindings(connection, List.of("checked"));

        assertTrue(findings.stream().anyMatch(finding -> finding.function().equals("trigger_warned")),
                () -> "expected a finding for trigger_warned; got: " + findings);
        assertTrue(findings.stream().noneMatch(finding -> finding.function().equals("trigger_clean")),
                () -> "trigger_clean should produce no finding; got: " + findings);
    }

    /**
     * A trigger function attached to no relation cannot be analysed (the
     * analyser needs a trigger relation to resolve NEW/OLD), so it is reported
     * instead of silently skipped.
     */
    @Test
    void reportsUnattachedTriggerFunctions() throws Exception {
        List<PlpgsqlCheck.Finding> findings = PlpgsqlCheck.findFindings(connection, List.of("checked"));

        assertTrue(findings.stream().anyMatch(finding -> finding.function().equals("trigger_unattached")
                        && finding.message().contains("not attached")),
                () -> "trigger_unattached should be reported; got: " + findings);
        assertTrue(findings.stream().anyMatch(finding -> finding.function().equals("trigger_unattached_broken")
                        && finding.message().contains("not attached")),
                () -> "the broken unattached trigger function should be reported; got: " + findings);
    }

    /**
     * An in-body {@code @plpgsql_check_options} comment cannot suppress a
     * warning.
     */
    @Test
    void ignoreInBodySuppressionOptions() throws Exception {
        List<PlpgsqlCheck.Finding> findings = PlpgsqlCheck.findFindings(connection, List.of("checked"));

        assertTrue(findings.stream().anyMatch(finding -> finding.function().equals("incomment_suppressed")
                        && finding.message().contains("missing_column")),
                () -> "the in-comment option must not mute the warning; got: " + findings);
    }

    /**
     * A {@code plpgsql_check_pragma} call is reported, because it could disable
     * the analyser without a reviewed allow-list entry.
     */
    @Test
    void reportsPlpgsqlCheckPragmaUsage() throws Exception {
        List<PlpgsqlCheck.Finding> findings = PlpgsqlCheck.findFindings(connection, List.of("checked"));

        assertTrue(findings.stream().anyMatch(finding -> finding.function().equals("pragma_suppressed")
                        && finding.message().contains("plpgsql_check_pragma")),
                () -> "the pragma usage should be reported; got: " + findings);
    }

    /**
     * A body that does not compile is reported as a finding with no line (mapped
     * to {@code -1}) and no statement, and every independent error is collected
     * because {@code fatal_errors} is off.
     */
    @Test
    void reportsCompilationErrorsAndCollectsEveryError() throws Exception {
        List<PlpgsqlCheck.Finding> findings = PlpgsqlCheck.findFindings(connection, List.of("checked_fatal"));

        PlpgsqlCheck.Finding uncompilable = findings.stream()
                .filter(finding -> finding.function().equals("uncompilable"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("expected a finding for uncompilable; got: " + findings));
        assertEquals(-1, uncompilable.line(), uncompilable.describe());
        assertNull(uncompilable.statement(), uncompilable.describe());
        assertTrue(uncompilable.message().contains("syntax error"), uncompilable.describe());

        List<PlpgsqlCheck.Finding> errors = findings.stream()
                .filter(finding -> finding.function().equals("multiple_errors"))
                .filter(finding -> finding.level().equals("error"))
                .toList();
        assertTrue(errors.stream().anyMatch(finding -> finding.message().contains("missing_column")),
                () -> "expected the first error; got: " + errors);
        assertTrue(errors.stream().anyMatch(finding -> finding.message().contains("another_missing_column")),
                () -> "expected the second error too; got: " + errors);
    }

    /**
     * A finding is accepted when an allow-list entry matches it.
     */
    @Test
    void acceptsWhitelistedFindings() throws Exception {
        PlpgsqlCheck.Report report = PlpgsqlCheck.check(connection, List.of("checked"),
                List.of(new PlpgsqlCheck.AllowedFinding("checked", "warned", null, null, null),
                        new PlpgsqlCheck.AllowedFinding("checked", "incomment_suppressed", null, null, null),
                        new PlpgsqlCheck.AllowedFinding("checked", "pragma_suppressed", null, null, null),
                        new PlpgsqlCheck.AllowedFinding("checked", "broken_procedure", null, null, null),
                        new PlpgsqlCheck.AllowedFinding("checked", "trigger_warned", null, null, null),
                        new PlpgsqlCheck.AllowedFinding("checked", "trigger_unattached", null, null, null),
                        new PlpgsqlCheck.AllowedFinding("checked", "trigger_unattached_broken",
                                null, null, null)));

        assertTrue(report.isEmpty());
    }

    /**
     * With no allow-list entries, every finding is unexpected and there is
     * nothing stale.
     */
    @Test
    void reportsUnexpectedFindings() throws Exception {
        PlpgsqlCheck.Report report = PlpgsqlCheck.check(connection, List.of("checked"), List.of());

        assertFalse(report.isEmpty());
        assertFalse(report.unexpected().isEmpty());
        assertTrue(report.stale().isEmpty());
    }

    /**
     * An entry that matches no finding is reported as stale.
     */
    @Test
    void reportsStaleEntries() throws Exception {
        PlpgsqlCheck.AllowedFinding stale = new PlpgsqlCheck.AllowedFinding("checked", "absent", null, null, null);

        PlpgsqlCheck.Report report = PlpgsqlCheck.check(connection, List.of("checked"), List.of(stale));

        assertEquals(List.of(stale), report.stale());
        assertFalse(report.isEmpty());
    }

    /**
     * loadWhitelist reads the entries and leaves unset fields null; other keys
     * (such as a reason) are ignored.
     */
    @Test
    void loadsWhitelist() throws Exception {
        String yaml = """
                - schema: ddl_utils_lib
                  function: alter_table
                  level: security
                  statement: EXECUTE
                  message: text type variable is not sanitized
                  reason: accepted by design
                - function: only_function
                """;

        List<PlpgsqlCheck.AllowedFinding> allowed = PlpgsqlCheck.loadWhitelist(stream(yaml));

        assertEquals(2, allowed.size());
        assertEquals(new PlpgsqlCheck.AllowedFinding("ddl_utils_lib", "alter_table", "security",
                "EXECUTE", "text type variable is not sanitized"), allowed.get(0));
        assertEquals("only_function", allowed.get(1).function());
        assertNull(allowed.get(1).schema());
        assertNull(allowed.get(1).message());
    }

    /**
     * Overlapping entries are all marked as used, so a finding matched by more
     * than one entry does not leave the other entries stale.
     */
    @Test
    void overlappingEntriesAreNotStale() throws Exception {
        PlpgsqlCheck.Report report = PlpgsqlCheck.check(connection, List.of("checked"), List.of(
                new PlpgsqlCheck.AllowedFinding("checked", "warned", null, null, null),
                new PlpgsqlCheck.AllowedFinding("checked", null, null, null, null)));

        assertTrue(report.isEmpty());
    }

    /**
     * loadWhitelist rejects a document that is not a list of mappings, an entry
     * that sets none of the recognised keys, and malformed YAML as IOException.
     */
    @Test
    void rejectsMalformedWhitelist() {
        assertThrows(IOException.class, () -> PlpgsqlCheck.loadWhitelist(stream("schema: x")));
        assertThrows(IOException.class, () -> PlpgsqlCheck.loadWhitelist(stream("- just-a-string")));
        assertThrows(IOException.class, () -> PlpgsqlCheck.loadWhitelist(stream("- schemas: misspelled")));
        assertThrows(IOException.class, () -> PlpgsqlCheck.loadWhitelist(stream("not: [valid")));
        assertThrows(IOException.class, () -> PlpgsqlCheck.loadWhitelist(stream("""
                - message: {a: b}
                """)));
        assertThrows(IOException.class, () -> PlpgsqlCheck.loadWhitelist(stream("""
                - message: [a]
                """)));
    }

    /**
     * A misspelled key is rejected instead of being ignored and silently
     * widening the entry to every finding of the named function.
     */
    @Test
    void rejectsUnknownWhitelistKeys() {
        IOException failure = assertThrows(IOException.class,
                () -> PlpgsqlCheck.loadWhitelist(stream("""
                        - function: f
                          mesage: misspelled
                        """)));

        assertTrue(failure.getMessage().contains("unknown key"), failure.getMessage());
    }

    /**
     * An empty whitelist document means no finding is accepted, matching the
     * linter whitelist semantics.
     */
    @Test
    void acceptsAnEmptyWhitelist() throws Exception {
        assertTrue(PlpgsqlCheck.loadWhitelist(stream("")).isEmpty());
    }

    /**
     * An entry matches a finding when every non-null field is equal.
     */
    @Test
    void matchesFindingsFieldByField() {
        PlpgsqlCheck.Finding finding = new PlpgsqlCheck.Finding("s", "f", 7, "warning", "DECLARE", "msg");

        // An all-null entry would match every finding; it is rejected.
        assertThrows(IllegalArgumentException.class,
                () -> new PlpgsqlCheck.AllowedFinding(null, null, null, null, null));

        assertTrue(new PlpgsqlCheck.AllowedFinding("s", null, null, null, null).matches(finding));
        assertTrue(new PlpgsqlCheck.AllowedFinding("s", "f", "warning", "DECLARE", "msg").matches(finding));
        assertFalse(new PlpgsqlCheck.AllowedFinding("other", null, null, null, null).matches(finding));
        assertFalse(new PlpgsqlCheck.AllowedFinding(null, null, "security", null, null).matches(finding));

        assertEquals("s.f:7: warning: msg", finding.describe());
        assertEquals("s.f warning: msg", new PlpgsqlCheck.AllowedFinding("s", "f", "warning", null, "msg").describe());
    }

    /**
     * The Debian base tag is derived from the image reference, including a
     * digest-pinned one, and drops the Alpine variant suffix.
     */
    @Test
    void derivesTheBaseTagFromADigestPinnedImage() {
        assertEquals("17", baseTag("postgres:17-alpine"));
        assertEquals("19rc1", baseTag(
                "postgres:19rc1-alpine@sha256:0571e712ad11a80278d6850551ae50a224d1e27a0234bbdc7b39e8aed391f924"));
        assertEquals("16", baseTag("postgres:16"));
    }

    /**
     * A null or empty schema collection is rejected up front, and a null
     * allow-list is rejected, rather than NPE-ing inside the query or reporting a
     * confusing stale-whitelist failure.
     */
    @Test
    void rejectsMissingSchemasAndAllowList() {
        assertThrows(IllegalArgumentException.class, () -> PlpgsqlCheck.findFindings(null, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> PlpgsqlCheck.findFindings(connection, List.of("missing_schema")));
        assertThrows(IllegalArgumentException.class,
                () -> PlpgsqlCheck.findFindings(connection, List.of(" ")));
        assertThrows(IllegalArgumentException.class,
                () -> PlpgsqlCheck.findFindings(connection, java.util.Arrays.asList((String) null)));
        assertThrows(NullPointerException.class, () -> PlpgsqlCheck.findFindings(null, null));
        assertThrows(NullPointerException.class, () -> PlpgsqlCheck.check(null, List.of("public"), null));
        assertThrows(NullPointerException.class,
                () -> PlpgsqlCheck.check(connection, List.of("checked"),
                        java.util.Arrays.asList((PlpgsqlCheck.AllowedFinding) null)));
    }
}
