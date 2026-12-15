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

    private static List<String> failureMessages(EngineExecutionResults results) {
        return results.containerEvents().failed()
                .map(event -> event.getRequiredPayload(TestExecutionResult.class))
                .map(result -> result.getThrowable().map(Throwable::getMessage).orElse(""))
                .toList();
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
}
