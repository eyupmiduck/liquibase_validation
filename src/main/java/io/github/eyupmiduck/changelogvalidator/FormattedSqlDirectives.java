package io.github.eyupmiduck.changelogvalidator;

import java.util.regex.Pattern;

/**
 * Shared recognition rules for Liquibase formatted-SQL markers and directives.
 *
 * <p>Liquibase matches the marker and directives with a regular expression that
 * allows whitespace between {@code --} and the directive word (for example
 * {@code -- changeset a:1} and {@code -- rollback DROP TABLE t}). The validator
 * and the linter's model use these helpers so a file Liquibase runs is not
 * missed as raw SQL.
 */
public final class FormattedSqlDirectives {

    private static final Pattern MARKER =
            Pattern.compile("(?i)^\\s*--\\s*liquibase\\s+formatted\\s+sql\\s*$");

    private FormattedSqlDirectives() {
    }

    /**
     * Returns whether {@code line} is a Liquibase formatted-SQL marker line,
     * matching Liquibase's flexible whitespace before and after {@code --}.
     *
     * @param line the line to test
     * @return {@code true} for the formatted-SQL marker
     */
    public static boolean isMarker(String line) {
        return MARKER.matcher(line).matches();
    }

    /**
     * Removes whitespace between the leading {@code --} and the instruction word
     * so the same directive checks handle {@code --changeset} and
     * {@code -- changeset}. Ordinary comment lines are left otherwise intact.
     *
     * @param strippedLine the line with outer whitespace already stripped
     * @return the line with whitespace after {@code --} removed
     */
    public static String normaliseDirective(String strippedLine) {
        if (!strippedLine.startsWith("--")) {
            return strippedLine;
        }
        int cursor = 2;
        while (cursor < strippedLine.length() && isRegexWhitespace(strippedLine.charAt(cursor))) {
            cursor++;
        }
        return cursor == 2 ? strippedLine : "--" + strippedLine.substring(cursor);
    }

    /**
     * Matches the horizontal whitespace accepted by the Java regular-expression
     * directives and marker patterns, rather than the wider Unicode
     * {@link Character#isWhitespace(int)} set.
     */
    private static boolean isRegexWhitespace(char character) {
        return character == ' ' || character == '\t' || character == '\f' || character == '\u000B';
    }
}
