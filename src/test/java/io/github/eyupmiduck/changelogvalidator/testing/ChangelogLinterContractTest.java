package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the shared {@link ChangelogLinterContract} against the library's own
 * fixture changelog, using an explicit fixture config so the contract's
 * required-config path is exercised here too.
 */
class ChangelogLinterContractTest extends ChangelogLinterContract {

    @Override
    protected Path configFile() {
        return Path.of("src/test/resources/testing/linter-config.yml");
    }

    /**
     * The inherited contract applies the configured include/exclude/failOn
     * settings: a validating constraint fails the verify gate when the rule is
     * included at warning threshold, naming the rule.
     */
    @Test
    void consumerConfigGatesThroughTheInheritedContract(@TempDir Path tempDir) throws IOException {
        Path master = tempDir.resolve("master.xml");
        Files.writeString(master, """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                    <changeSet id="001-check" author="a" dbms="postgresql">
                        <sql>ALTER TABLE app.t ADD CONSTRAINT c CHECK (x > 0);</sql>
                        <rollback/>
                    </changeSet>
                </databaseChangeLog>
                """);
        Path config = tempDir.resolve("liquibase-linter.yml");
        Files.writeString(config, """
                failOn: warning
                exclude:
                  - block-raw-alter-table
                include:
                  - require-not-valid-constraint
                """);
        Path whitelist = tempDir.resolve("missing-whitelist.yml");
        ChangelogLinterContract contract = new ChangelogLinterContract() {
            @Override
            protected Path configFile() {
                return config;
            }

            @Override
            protected Path whitelistFile() {
                return whitelist;
            }

            @Override
            protected Path changelogRoot() {
                return tempDir;
            }

            @Override
            protected Path master() {
                return master;
            }
        };

        AssertionError failure = assertThrows(AssertionError.class, contract::changelogPassesTheVerifyGate);

        assertTrue(failure.getMessage().contains("require-not-valid-constraint"), failure.getMessage());
    }
}
