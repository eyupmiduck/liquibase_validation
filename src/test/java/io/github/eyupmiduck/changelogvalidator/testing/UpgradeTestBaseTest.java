package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.engine.JupiterTestEngine;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.testkit.engine.EngineExecutionResults;
import org.junit.platform.testkit.engine.EngineTestKit;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises {@link UpgradeTestBase} against a real PostgreSQL, with a fixture
 * jar standing in for the previous release.
 *
 * <p>The fixture jar holds the same classpath changelog, so the previous run
 * applies its changesets and the current run applies none. That is the strongest
 * assertion that the jar accessor and the classpath accessor record the same
 * {@code FILENAME}: a mismatch would make the second run attempt (and fail) to
 * re-apply the shipped changesets.
 */
class UpgradeTestBaseTest extends UpgradeTestBase {

    private static Path buildFixtureJar() throws IOException {
        Path db = ChangelogTestSupport.changelogRoot().getParent();
        Path fixture = Path.of("target", "upgrade-test-fixture");
        Files.createDirectories(fixture);
        Path jar = fixture.resolve("previous.jar");
        try (OutputStream output = Files.newOutputStream(jar);
             JarOutputStream jarOutput = new JarOutputStream(output);
             Stream<Path> paths = Files.walk(db)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                String name = "db/" + db.relativize(path).toString().replace(File.separatorChar, '/');
                jarOutput.putNextEntry(new JarEntry(name));
                Files.copy(path, jarOutput);
                jarOutput.closeEntry();
            }
        }
        return jar;
    }

    /**
     * Builds a previous-release jar whose master changelog differs from the
     * current classpath changelog.
     */
    private static Path buildDivergentJar() throws IOException {
        Path fixture = Path.of("target", "upgrade-test-fixture", "divergent");
        Files.createDirectories(fixture);
        Path jar = fixture.resolve("previous.jar");
        String master = """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog
                        xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                        xmlns="http://www.liquibase.org/xml/ns/dbchangelog"
                        xsi:schemaLocation="http://www.liquibase.org/xml/ns/dbchangelog
                                            https://www.liquibase.org/xml/ns/dbchangelog/dbchangelog-latest.xsd">
                    <changeSet id="previous-001" author="lee.horner" dbms="postgresql">
                        <sql>CREATE TABLE public.upgrade_only (id integer);</sql>
                    </changeSet>
                </databaseChangeLog>
                """;
        try (JarOutputStream jarOutput = new JarOutputStream(Files.newOutputStream(jar))) {
            jarOutput.putNextEntry(new JarEntry("db/changelog/db.changelog-master.xml"));
            jarOutput.write(master.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jarOutput.closeEntry();
        }
        return jar;
    }

    private static Path buildFormattingJar() throws IOException {
        Path fixture = Path.of("target", "upgrade-test-fixture", "formatting");
        Files.createDirectories(fixture);
        Path jar = fixture.resolve("previous.jar");
        String prefix = "db/changelog-formatting/";
        String master = TestResources.read(prefix + "db.changelog-master.xml");
        String schema = TestResources.read(prefix + "changes/sql_changes/001-create-schema.sql");
        String schemaRollback = TestResources.read(prefix + "changes/rollback/001-create-schema-rollback.sql");
        String functionRollback = TestResources.read(prefix + "changes/rollback/002-create-function-rollback.sql");
        String previousFunction = """
                CREATE OR REPLACE FUNCTION formatting_app.value() RETURNS integer
                LANGUAGE plpgsql
                AS $function$
                BEGIN
                        RETURN 1;
                END
                $function$
                """;
        try (JarOutputStream jarOutput = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Map.Entry<String, String> entry : Map.of(
                    prefix + "db.changelog-master.xml", master,
                    prefix + "changes/sql_changes/001-create-schema.sql", schema,
                    prefix + "changes/rollback/001-create-schema-rollback.sql", schemaRollback,
                    prefix + "changes/rollback/002-create-function-rollback.sql", functionRollback,
                    prefix + "changes/procedures/formatting_app/value.sql", previousFunction).entrySet()) {
                jarOutput.putNextEntry(new JarEntry(entry.getKey()));
                jarOutput.write(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                jarOutput.closeEntry();
            }
        }
        return jar;
    }

    private static List<String> failureMessages(EngineExecutionResults results) {
        return results.containerEvents().failed()
                .map(event -> event.getRequiredPayload(TestExecutionResult.class))
                .map(result -> result.getThrowable().map(Throwable::getMessage).orElse(""))
                .toList();
    }

    /**
     * A previous release whose schema differs from the current build must fail
     * the catalog comparison, not pass because the comparison ran on empty or
     * equal captures.
     */
    @Test
    void failsWhenThePreviousReleaseLeavesACatalogDifference() {
        EngineExecutionResults results = EngineTestKit.engine(new JupiterTestEngine())
                .selectors(DiscoverySelectors.selectClass(DivergentPreviousRelease.class))
                .execute();

        assertTrue(failureMessages(results).stream()
                        .anyMatch(message -> message.contains("upgraded schema differs from the from-scratch build")
                                && message.contains("relation/public.upgrade_only")),
                () -> "expected a catalog difference failure, got: " + failureMessages(results));
    }

    /**
     * A previous release whose released routine differs from the current build
     * only by formatting whitespace is skipped by Liquibase's normalised
     * checksum and still passes the catalog comparison against the fresh build.
     */
    @Test
    void passesWhenThePreviousReleaseDiffersOnlyByRoutineFormatting() {
        EngineExecutionResults results = EngineTestKit.engine(new JupiterTestEngine())
                .selectors(DiscoverySelectors.selectClass(FormattingOnlyUpgrade.class))
                .execute();

        assertTrue(failureMessages(results).isEmpty() && results.testEvents().failed().count() == 0,
                () -> "expected the formatting-only upgrade to pass, got: " + failureMessages(results));
        assertTrue(results.testEvents().succeeded().count() > 0,
                "the fixture test method should have run");
    }

    /**
     * A missing previous release fails rather than skipping the whole upgrade
     * test. A project's first release must opt out explicitly.
     */
    @Test
    void failsWhenThePreviousReleaseIsMissing() {
        EngineExecutionResults results = EngineTestKit.engine(new JupiterTestEngine())
                .selectors(DiscoverySelectors.selectClass(MissingPreviousRelease.class))
                .execute();

        assertTrue(failureMessages(results).stream()
                        .anyMatch(message -> message.contains("no published release below")),
                () -> "expected a missing-release failure, got: " + failureMessages(results));
    }

    /**
     * The coordinates are unused because the fixture jar is supplied directly.
     */
    @Override
    protected PublishedRelease.Coordinates releaseCoordinates() {
        return new PublishedRelease.Coordinates(
                "https://example.invalid/repo", "io.github.eyupmiduck", "liquibase-validation", "9999.0.0");
    }

    /**
     * Supplies a jar built from the classpath changelog fixture.
     */
    @Override
    protected Optional<Path> previousReleaseJar() {
        try {
            return Optional.of(buildFixtureJar());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The previous release's changesets are recorded, the current changelog adds
     * nothing, and the upgraded database is usable as the test role.
     */
    @Test
    void appliesThePreviousReleaseAndSkipsTheAlreadyAppliedChangesets() {
        assertEquals(List.of("001-placeholder"), report().previousRelease());
        assertTrue(report().currentRelease().isEmpty(),
                () -> "no changeset should run on top of the shipped release, but got "
                        + report().currentRelease());
        assertEquals(1, upgradeDsl().fetchOne("SELECT 1").get(0, Integer.class));
        assertTrue(upgradeDatabaseName().startsWith("upgrade_"));
    }

    /**
     * A previous-release fixture that creates a table the current changelog does
     * not create.
     */
    static class DivergentPreviousRelease extends UpgradeTestBase {

        @Override
        protected PublishedRelease.Coordinates releaseCoordinates() {
            return new PublishedRelease.Coordinates(
                    "https://example.invalid/repo", "io.github.eyupmiduck",
                    "liquibase-validation", "9999.0.0");
        }

        @Override
        protected Optional<Path> previousReleaseJar() {
            try {
                return Optional.of(buildDivergentJar());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Test
        void upgradeTestBody() {
        }
    }

    /**
     * A previous-release fixture whose runOnChange routine body differs from the
     * current classpath changelog only by indentation and line breaks.
     */
    static class FormattingOnlyUpgrade extends UpgradeTestBase {

        private static final PostgresTestBase.Configuration CONFIGURATION =
                new PostgresTestBase.Configuration(
                        "test", "test", "test", "test", "test",
                        PostgresTestBase.DEFAULT_POSTGRES_IMAGE,
                        "db/changelog-formatting/db.changelog-master.xml",
                        "formatting_databasechangelog", "formatting_databasechangeloglock",
                        null, null);

        private static final ProjectProfile PROFILE =
                ProjectProfile.builder(CONFIGURATION)
                        .managedSchemas("formatting_app")
                        .build();

        @Override
        protected ProjectProfile projectProfile() {
            return PROFILE;
        }

        @Override
        protected PublishedRelease.Coordinates releaseCoordinates() {
            return new PublishedRelease.Coordinates(
                    "https://example.invalid/repo", "io.github.eyupmiduck",
                    "liquibase-validation", "9999.0.0");
        }

        @Override
        protected Optional<Path> previousReleaseJar() {
            try {
                return Optional.of(buildFormattingJar());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /**
         * Liquibase skips the whitespace-only checked-in changeset, the upgraded
         * routine still works, and its raw body really differs from the current
         * resource so the catalog comparison exercises formatting normalisation.
         */
        @Test
        void upgradeSkipsFormattingOnlyEditAndKeepsTheRoutine() throws IOException {
            assertEquals(List.of("001-create-schema", "002-create-function"), report().previousRelease());
            assertTrue(report().currentRelease().isEmpty(),
                    () -> "a formatting-only edit must keep the changeset checksum, but current applied "
                            + report().currentRelease());
            assertEquals(1, upgradeDsl().fetchOne("SELECT formatting_app.value()").get(0, Integer.class));

            String currentSql = TestResources.read(
                    "db/changelog-formatting/changes/procedures/formatting_app/value.sql");
            String upgradedDefinition = upgradeDsl().fetchOne(
                            "SELECT pg_get_functiondef(?::regprocedure)", "formatting_app.value()")
                    .get(0, String.class);
            assertTrue(currentSql.contains("\n    RETURN 1;"), currentSql);
            assertTrue(upgradedDefinition.contains("\n        RETURN 1;"), upgradedDefinition);
        }
    }

    /**
     * A previous-release fixture with no release at all, standing in for a 404.
     */
    static class MissingPreviousRelease extends UpgradeTestBase {

        @Override
        protected PublishedRelease.Coordinates releaseCoordinates() {
            return new PublishedRelease.Coordinates(
                    "https://example.invalid/repo", "io.github.eyupmiduck",
                    "liquibase-validation", "9999.0.0");
        }

        @Override
        protected Optional<Path> previousReleaseJar() {
            return Optional.empty();
        }

        @Test
        void upgradeTestBody() {
        }
    }
}
