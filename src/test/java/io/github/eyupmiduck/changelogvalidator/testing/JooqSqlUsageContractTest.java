package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Runs the shared {@link JooqSqlUsageContract} against a compliant Java test
 * source tree, exercising the inherited test and its source-root plumbing.
 */
class JooqSqlUsageContractTest extends JooqSqlUsageContract {

    @TempDir
    Path sourceRoot;

    /**
     * Creates a compliant test source using jOOQ and allowed raw-SQL categories.
     *
     * @throws IOException if the fixture cannot be written
     */
    @BeforeEach
    void createFixture() throws IOException {
        Path file = sourceRoot.resolve("FixtureTest.java");
        Files.writeString(file, """
                class FixtureTest {
                    void test(DSLContext dsl) {
                        dsl.fetchOne("SELECT pg_catalog.has_table_privilege('someone', 'public.widget', 'SELECT')");
                        dsl.execute("CREATE TABLE public.tmp (id bigint)");
                        dsl.fetchOne("SELECT * FROM other.widget");
                        dsl.selectFrom(MIGRATION_RUN).fetch();
                    }
                }
                """);
    }

    /**
     * The fixture directory is the source root.
     *
     * @return the fixture directory
     */
    @Override
    protected Path sourceRoot() {
        return sourceRoot;
    }
}
