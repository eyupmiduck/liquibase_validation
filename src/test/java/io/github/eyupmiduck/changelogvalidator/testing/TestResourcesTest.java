package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link TestResources}: reading one classpath resource and reading
 * every {@code .sql} file under a classpath directory in a deterministic order.
 */
class TestResourcesTest {

    /**
     * A single classpath resource is read as text.
     */
    @Test
    void readsAClasspathResource() throws IOException {
        assertTrue(TestResources.read("db/changelog/changes/sql_changes/001-placeholder.sql")
                .contains("SELECT 1;"));
    }

    /**
     * Every {@code .sql} file under a directory is returned in file-name order.
     */
    @Test
    void readsSqlFilesInNameOrder() throws IOException {
        List<String> contents = TestResources.readSqlFiles("testing");

        assertEquals(List.of(
                TestResources.read("testing/contracts/bad-layout/changes/sql_changes/001-create.sql"),
                TestResources.read("testing/contracts/bad-naming/changes/sql_changes/001-ok.sql"),
                TestResources.read("testing/contracts/bad-orphan/changes/sql_changes/001-referenced.sql"),
                TestResources.read("testing/contracts/bad-orphan/changes/sql_changes/002-orphan.sql"),
                TestResources.read("testing/contracts/bad-routine-files/functions-rollback/app/foo-rollback.sql"),
                TestResources.read("testing/contracts/bad-routine-files/functions/app/foo.sql"),
                TestResources.read("testing/grants-forward-both.sql"),
                TestResources.read("testing/grants-forward-extra.sql"),
                TestResources.read("testing/grants-forward-stale.sql"),
                TestResources.read("testing/grants-forward.sql"),
                TestResources.read("testing/grants-objects-forward.sql"),
                TestResources.read("testing/grants-objects-rollback-missing.sql"),
                TestResources.read("testing/grants-objects-rollback-stale.sql"),
                TestResources.read("testing/grants-objects-rollback.sql"),
                TestResources.read("testing/grants-rollback-no-public.sql"),
                TestResources.read("testing/grants-rollback-one.sql"),
                TestResources.read("testing/grants-rollback-public-missing.sql"),
                TestResources.read("testing/grants-rollback-stale.sql"),
                TestResources.read("testing/grants-rollback.sql"),
                TestResources.read("testing/grants-variants-forward.sql"),
                TestResources.read("testing/grants-variants-rollback.sql")), contents);
    }

    /**
     * A missing resource or directory fails loudly rather than yielding empty
     * content.
     */
    @Test
    void rejectsAMissingResourceOrDirectory() {
        assertThrows(AssertionError.class, () -> TestResources.read("no/such/resource.sql"));
        assertThrows(IOException.class, () -> TestResources.readSqlFiles("no/such/directory"));
    }

    /**
     * A directory with no SQL files yields an empty list rather than failing.
     */
    @Test
    void acceptsADirectoryWithNoSqlFiles() throws IOException {
        assertEquals(List.of(), TestResources.readSqlFiles("sarif"));
    }
}
