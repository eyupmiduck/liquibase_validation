package io.github.eyupmiduck.changelogvalidator.testing;

import io.github.eyupmiduck.changelogvalidator.JooqSqlUsageCheck;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract for a consuming project's jOOQ usage test: Java test sources must
 * not execute hand-written SQL against generated database schemas or objects
 * where jOOQ's generated tables, views and routines can be used.
 *
 * <p>A consumer extends this class, returns its one {@link ProjectProfile} from
 * {@link #projectProfile()} so the generated schemas default to the profile's
 * managed schemas, and overrides {@link #sourceRoot()} only when its test
 * sources are not under {@code src/test/java}. Add expected exceptions to
 * {@link #allowedRawSql()}; an entry that matches nothing is stale and fails.
 *
 * <p>The check accepts raw SQL for DDL, session settings, locks, privileges,
 * catalog administration, {@code EXPLAIN}, SQL templates passed to generated
 * routines, and SQL strings that merely name a generated object inside a
 * literal or comment. It can also check project-specific helper methods that
 * execute SQL by adding their names to {@link #additionalRawSqlMethods()}, and
 * unqualified generated object names through {@link #generatedObjectNames()}.
 */
public abstract class JooqSqlUsageContract {

    /**
     * The project profile, used for the generated schemas.
     *
     * @return the project profile
     */
    protected ProjectProfile projectProfile() {
        return ProjectProfile.DEFAULT;
    }

    /**
     * The Java test source directory to scan.
     *
     * @return the source root
     */
    protected Path sourceRoot() {
        return Path.of("src", "test", "java");
    }

    /**
     * The generated schemas whose raw SQL references are forbidden.
     *
     * @return the generated schemas, defaulting to the profile's managed schemas
     */
    protected Collection<String> generatedSchemas() {
        return projectProfile().managedSchemas();
    }

    /**
     * Additional unqualified generated table, view or routine names to check.
     *
     * @return the generated object names, empty by default
     */
    protected Collection<String> generatedObjectNames() {
        return Set.of();
    }

    /**
     * Project-specific helper methods whose first argument is raw SQL, in
     * addition to the default jOOQ/JDBC execution methods.
     *
     * @return the extra method names, empty by default
     */
    protected Collection<String> additionalRawSqlMethods() {
        return Set.of();
    }

    /**
     * Explicitly allowed raw-SQL exceptions.
     *
     * @return the allow-list, empty by default
     */
    protected Collection<JooqSqlUsageCheck.AllowedRawSql> allowedRawSql() {
        return Set.of();
    }

    /**
     * Java test sources do not execute raw SQL against generated objects outside
     * the explicit allow-list, and every allow-list entry matches a violation.
     *
     * @throws IOException if a test source cannot be read or parsed
     */
    @Test
    void rawSqlUsesJooqForGeneratedObjects() throws IOException {
        Set<String> rawSqlMethods = new LinkedHashSet<>(JooqSqlUsageCheck.defaultRawSqlMethods());
        rawSqlMethods.addAll(additionalRawSqlMethods());
        JooqSqlUsageCheck.Options options = new JooqSqlUsageCheck.Options(
                Set.copyOf(generatedSchemas()), Set.copyOf(generatedObjectNames()), rawSqlMethods);
        JooqSqlUsageCheck.Report report = JooqSqlUsageCheck.inspect(
                sourceRoot(), options, allowedRawSql());
        assertTrue(report.scannedFiles() > 0,
                () -> "no Java source files found under " + sourceRoot()
                        + "; the jOOQ usage check would be vacuous");
        assertEquals(List.of(), report.unexpected().stream()
                        .map(JooqSqlUsageCheck.Violation::describe).toList(),
                () -> "raw SQL targets generated objects; use jOOQ's generated tables/routines"
                        + " or the DSL, or add an explicit allowedRawSql() entry:\n"
                        + report.unexpected().stream()
                        .map(JooqSqlUsageCheck.Violation::describe)
                        .collect(Collectors.joining("\n")));
        assertEquals(List.of(), report.staleAllowList().stream()
                        .map(JooqSqlUsageCheck.AllowedRawSql::describe).toList(),
                () -> "allowedRawSql() entries that matched no raw-SQL violation:\n"
                        + report.staleAllowList().stream()
                        .map(JooqSqlUsageCheck.AllowedRawSql::describe)
                        .collect(Collectors.joining("\n")));
    }
}
