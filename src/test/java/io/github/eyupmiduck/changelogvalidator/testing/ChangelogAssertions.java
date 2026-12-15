package io.github.eyupmiduck.changelogvalidator.testing;

import io.github.eyupmiduck.changelogvalidator.ChangelogLayoutCheck;
import io.github.eyupmiduck.changelogvalidator.ChangelogValidator;
import io.github.eyupmiduck.changelogvalidator.RoutineFileCheck;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reusable assertions over a Liquibase changelog graph, so consumers share one
 * implementation of the naming and orphan checks instead of copying them.
 *
 * <p>The static helpers read the changelog as files and therefore require an
 * exploded (non-{@code jar:}) test classpath; see
 * {@link ChangelogTestSupport}.
 */
public final class ChangelogAssertions {

    /**
     * The canonical changeSet id pattern shared by the consumers: either a
     * {@code NNN-name} schema/table id (a three-digit prefix followed by
     * hyphen/underscore-separated alphanumeric segments) or a stored-object id of
     * the form {@code function-<schema>.<name>} / {@code procedure-<schema>.<name>}
     * / {@code trigger-<schema>.<name>}. Overloads of one routine share a
     * changeset, so the id is the routine's schema and name, not its signature.
     */
    public static final Pattern CHANGESET_ID_PATTERN = Pattern.compile(
            "^(?:\\d{3}[-_][A-Za-z0-9]+(?:[-_][A-Za-z0-9]+)*"
                    + "|(?:function|procedure|trigger)-[A-Za-z_][A-Za-z0-9_]*\\.[A-Za-z_][A-Za-z0-9_]*)$");

    private ChangelogAssertions() {
    }

    /**
     * Asserts that every changeSet id reachable from the master changelog matches
     * {@link #CHANGESET_ID_PATTERN}.
     *
     * @param changelogRoot the changelog root directory
     * @param master        the master changelog file
     * @throws IOException if the changelog graph cannot be read
     */
    public static void assertChangeSetsFollowNaming(Path changelogRoot, Path master) throws IOException {
        assertChangeSetsFollowNaming(changelogRoot, master, CHANGESET_ID_PATTERN);
    }

    /**
     * Asserts that no SQL file name under {@code changesRoot} violates the
     * {@code NNN-name.sql} pattern (a three-digit prefix followed by a hyphen or
     * underscore).
     *
     * @param changesRoot the changes directory that holds the SQL files
     * @throws IOException if the directory cannot be read
     */
    public static void assertSqlFilesAreNumbered(Path changesRoot) throws IOException {
        List<Path> sqlFiles;
        try (Stream<Path> walk = Files.walk(changesRoot.toAbsolutePath().normalize())) {
            sqlFiles = walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".sql"))
                    .toList();
        }
        assertFalse(sqlFiles.isEmpty(),
                () -> "no SQL files found under " + changesRoot + "; the naming check would be vacuous");
        List<Path> invalid = ChangelogValidator.findInvalidlyNamedSqlFiles(changesRoot);
        assertTrue(invalid.isEmpty(), () -> "Invalidly named SQL files: " + invalid);
    }

    /**
     * Asserts that every changeSet id reachable from the master changelog
     * matches {@code idPattern}.
     *
     * @param changelogRoot the changelog root directory
     * @param master        the master changelog file
     * @param idPattern     the accepted changeSet id pattern
     * @throws IOException if the changelog graph cannot be read
     */
    public static void assertChangeSetsFollowNaming(Path changelogRoot, Path master, Pattern idPattern)
            throws IOException {
        int checked = ChangelogValidator.countChangeSets(changelogRoot, master);
        assertTrue(checked > 0,
                () -> "no changeSet ids found under " + changelogRoot + "; the naming check would be vacuous");
        List<ChangelogValidator.InvalidChangeSet> invalid =
                ChangelogValidator.findInvalidlyNamedChangeSets(changelogRoot, master, idPattern);
        assertTrue(invalid.isEmpty(), () -> "Invalidly named changeSets: " + invalid);
    }

    /**
     * Asserts that every {@code .sql} file in the changelog tree is reached by
     * the changelog graph, and that the graph references at least one SQL file.
     *
     * <p>It enumerates the SQL files with an independent filesystem walk rather
     * than trusting the validator's own traversal to discover them, so a
     * regression in the traversal cannot make the check pass vacuously.
     *
     * @param changelogRoot the changelog root directory
     * @param master        the master changelog file
     * @throws IOException if the changelog tree cannot be read
     */
    public static void assertNoOrphanedSqlFiles(Path changelogRoot, Path master) throws IOException {
        Set<Path> allSql = new TreeSet<>();
        try (Stream<Path> walk = Files.walk(changelogRoot)) {
            walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".sql"))
                    .map(path -> path.toAbsolutePath().normalize())
                    .forEach(allSql::add);
        }
        assertFalse(allSql.isEmpty(), "expected the changelog tree to contain SQL files");

        // The validator reports paths relative to the changelog root; resolve
        // them the same way as the independent walk so the two sets compare.
        Set<Path> referenced =
                ChangelogValidator.findReferencedSqlFiles(changelogRoot, master).stream()
                        .map(path -> path.isAbsolute() ? path : changelogRoot.resolve(path))
                        .map(path -> path.toAbsolutePath().normalize())
                        .collect(Collectors.toCollection(TreeSet::new));
        assertFalse(referenced.isEmpty(), "expected the changelog graph to reference SQL files");

        Set<Path> unreferenced = new TreeSet<>(allSql);
        unreferenced.removeAll(referenced);
        assertTrue(unreferenced.isEmpty(), () -> "SQL files the changelog never reaches: " + unreferenced);

        assertTrue(ChangelogValidator.findOrphanedSqlFiles(changelogRoot, master).isEmpty(),
                "the validator should report no orphaned SQL files");
    }

    /**
     * Asserts that every file-based changeset uses the path its id promises and
     * has a matching rollback file, and that every routine or trigger file
     * declares the object its path names.
     *
     * @param changelogRoot the changelog root directory
     * @param master        the master changelog file
     * @throws IOException if the changelog graph or a SQL file cannot be read
     */
    public static void assertLayoutFollowsConvention(Path changelogRoot, Path master) throws IOException {
        assertLayoutFollowsConvention(changelogRoot, master, true);
    }

    /**
     * Asserts the in-place file layout convention, optionally allowing a
     * file-based changeset to omit its rollback file.
     *
     * @param changelogRoot    the changelog root directory
     * @param master           the master changelog file
     * @param rollbackRequired whether a file-based changeset must have a rollback
     *                         file
     * @throws IOException if the changelog graph or a SQL file cannot be read
     */
    public static void assertLayoutFollowsConvention(Path changelogRoot, Path master, boolean rollbackRequired)
            throws IOException {
        List<ChangelogLayoutCheck.Violation> violations =
                ChangelogLayoutCheck.findViolations(changelogRoot, master, rollbackRequired);
        assertTrue(violations.isEmpty(), () -> "changelog layout violations:\n"
                + violations.stream()
                .map(ChangelogLayoutCheck.Violation::describe)
                .collect(Collectors.joining("\n")));
    }

    /**
     * Asserts that every file under the {@code functions/}, {@code procedures/}
     * and {@code triggers/} trees declares exactly the object its path names,
     * that every forward file has a matching rollback file, and that every
     * rollback file drops the corresponding object.
     *
     * @param changesRoot the changes directory holding the routine trees
     * @throws IOException if a SQL file cannot be read
     */
    public static void assertRoutineFilesFollowConvention(Path changesRoot) throws IOException {
        long routines = 0;
        for (String directory : List.of("functions", "procedures", "triggers")) {
            Path root = changesRoot.resolve(directory);
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                routines += walk.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith(".sql"))
                        .count();
            }
        }
        assertTrue(routines > 0,
                () -> "no routine files found under " + changesRoot
                        + "; the routine-file check would be vacuous");
        List<RoutineFileCheck.Violation> violations = RoutineFileCheck.findViolations(changesRoot);
        assertTrue(violations.isEmpty(), () -> "routine file violations:\n"
                + violations.stream()
                .map(RoutineFileCheck.Violation::describe)
                .collect(Collectors.joining("\n")));
    }
}
