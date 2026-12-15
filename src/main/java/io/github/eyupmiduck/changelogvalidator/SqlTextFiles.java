package io.github.eyupmiduck.changelogvalidator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Reads SQL files as UTF-8 and removes a leading byte-order mark, matching
 * Liquibase's BOM-aware reader so a BOM does not become an ERROR token.
 */
public final class SqlTextFiles {

    private SqlTextFiles() {
    }

    /**
     * Reads {@code file} as UTF-8, stripping a leading U+FEFF byte-order mark.
     *
     * @param file the SQL file
     * @return the text without a leading BOM
     * @throws IOException if the file cannot be read
     */
    public static String readUtf8(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }
}
