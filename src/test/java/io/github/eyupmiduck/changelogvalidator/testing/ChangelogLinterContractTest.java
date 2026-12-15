package io.github.eyupmiduck.changelogvalidator.testing;

import java.nio.file.Path;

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
}
