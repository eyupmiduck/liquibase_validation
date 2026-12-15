package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link ChangelogAssertions} accepts the valid fixture changelog and
 * rejects a graph with a misnamed id or an orphaned SQL file.
 */
class ChangelogAssertionsTest {

    private static final Pattern IDS = Pattern.compile("\\d{3}[-_].+");

    /**
     * The fixture changelog passes the numbering, naming and orphan checks.
     */
    @Test
    void acceptsTheValidFixtureChangelog() {
        assertDoesNotThrow(() -> {
            ChangelogAssertions.assertSqlFilesAreNumbered(ChangelogTestSupport.changesRoot());
            ChangelogAssertions.assertChangeSetsFollowNaming(
                    ChangelogTestSupport.changelogRoot(), ChangelogTestSupport.master(), IDS);
            ChangelogAssertions.assertNoOrphanedSqlFiles(
                    ChangelogTestSupport.changelogRoot(), ChangelogTestSupport.master());
        });
    }

    /**
     * A changeSet id that does not match the pattern is reported.
     */
    @Test
    void rejectsAMisnamedChangeSet() {
        Path root = ChangelogTestSupport.changelogRoot();
        Path master = ChangelogTestSupport.master();
        // The fixture id 001-placeholder follows the pattern; a stricter pattern
        // that requires four digits must reject it.
        Pattern fourDigits = Pattern.compile("\\d{4}[-_].+");

        assertThrows(AssertionError.class,
                () -> ChangelogAssertions.assertChangeSetsFollowNaming(root, master, fourDigits));
    }

    /**
     * The canonical {@link ChangelogAssertions#CHANGESET_ID_PATTERN} accepts the
     * documented schema/table and stored-object ids and rejects malformed ones,
     * and the no-pattern overload uses it.
     */
    @Test
    void canonicalChangeSetIdPatternAcceptsAndRejects() {
        for (String valid : List.of(
                "001-create-schema",
                "999-grant_privileges",
                "006-create-migration-tables",
                "function-dml_utils.run_migration_chunks",
                "procedure-ddl_utils.ensure_not_null",
                "trigger-dml_utils_data.set_updated_at")) {
            assertTrue(ChangelogAssertions.CHANGESET_ID_PATTERN.matcher(valid).matches(), valid);
        }
        for (String invalid : List.of(
                "1-short",
                "0012-too-long",
                "function-dml_utils",
                "function-dml_utils.bad-name",
                "function-.name")) {
            assertFalse(ChangelogAssertions.CHANGESET_ID_PATTERN.matcher(invalid).matches(), invalid);
        }

        assertDoesNotThrow(() -> ChangelogAssertions.assertChangeSetsFollowNaming(
                ChangelogTestSupport.changelogRoot(), ChangelogTestSupport.master()));
    }

    /**
     * A directory whose name ends in {@code .sql} is not treated as an orphaned
     * SQL file.
     */
    @Test
    void ignoresDirectoriesEndingInSql(@TempDir Path root) throws IOException {
        Path changes = Files.createDirectories(root.resolve("changes"));
        Files.writeString(changes.resolve("001-real.sql"), "SELECT 1;");
        Files.createDirectories(changes.resolve("directory.sql"));
        Files.writeString(root.resolve("master.xml"), io.github.eyupmiduck.changelogvalidator.ChangelogTestSupport
                .changelog("<include file=\"changes/changes.xml\" relativeToChangelogFile=\"true\"/>"));
        Files.writeString(changes.resolve("changes.xml"), io.github.eyupmiduck.changelogvalidator.ChangelogTestSupport
                .changelog("""
                        <changeSet id="001-real" author="a">
                            <sqlFile path="001-real.sql" relativeToChangelogFile="true"/>
                        </changeSet>
                        """));

        assertDoesNotThrow(() -> ChangelogAssertions.assertNoOrphanedSqlFiles(
                root, root.resolve("master.xml")));
    }

    /**
     * A missing changelog root fails loudly rather than passing vacuously.
     */
    @Test
    void rejectsAMissingChangelogRoot() {
        Path missing = Path.of("no/such/changelog");
        assertThrows(java.io.IOException.class,
                () -> ChangelogAssertions.assertNoOrphanedSqlFiles(missing, missing.resolve("master.xml")));
    }

    /**
     * An empty changes tree fails the numbering check instead of passing
     * because there was nothing to inspect.
     */
    @Test
    void rejectsAChangesTreeWithoutSqlFiles(@TempDir Path root) throws IOException {
        Path changes = Files.createDirectories(root.resolve("changes"));

        AssertionError failure = assertThrows(AssertionError.class,
                () -> ChangelogAssertions.assertSqlFilesAreNumbered(changes));
        assertTrue(failure.getMessage().contains("no SQL files"), failure.getMessage());
    }

    /**
     * A changelog graph with no changesets fails the naming check instead of
     * passing because no id was inspected.
     */
    @Test
    void rejectsAChangelogWithoutChangesets(@TempDir Path root) throws IOException {
        Path master = root.resolve("db.changelog-master.xml");
        Files.writeString(master, io.github.eyupmiduck.changelogvalidator.ChangelogTestSupport.changelog(""));

        AssertionError failure = assertThrows(AssertionError.class,
                () -> ChangelogAssertions.assertChangeSetsFollowNaming(root, master, IDS));
        assertTrue(failure.getMessage().contains("no changeSet ids"), failure.getMessage());
    }

    /**
     * An empty routine tree fails instead of passing because no routine file was
     * inspected.
     */
    @Test
    void rejectsAnEmptyRoutineTree(@TempDir Path root) throws IOException {
        Files.createDirectories(root.resolve("functions"));
        Files.createDirectories(root.resolve("procedures"));
        Files.createDirectories(root.resolve("triggers"));

        AssertionError failure = assertThrows(AssertionError.class,
                () -> ChangelogAssertions.assertRoutineFilesFollowConvention(root));
        assertTrue(failure.getMessage().contains("no routine files"), failure.getMessage());
    }
}
