package io.github.eyupmiduck.changelogvalidator.linter.lexer;

import java.util.ArrayList;
import java.util.List;

/**
 * Decodes PostgreSQL string literal tokens and re-lexes their content while
 * keeping every token's absolute offset, line and column in the original input.
 *
 * <p>Dollar-quoted strings have no escapes, so their content is tokenized
 * directly. Standard and {@code E} strings collapse doubled quotes and, for
 * {@code E} strings, backslash escapes; the decoded text is tokenized, then each
 * token is mapped back to the source span of the characters it came from.
 */
public final class SqlStringLiterals {

    private SqlStringLiterals() {
    }

    /**
     * Returns the decoded content of a string literal token, or null when the
     * token is not a string literal or is malformed.
     *
     * @param token the token
     * @return the decoded literal value, or null
     */
    public static String literalValue(Token token) {
        if (token.type() == TokenType.DOLLAR_STRING) {
            String[] parts = dollarParts(token);
            return parts == null ? null : parts[1];
        }
        if (token.type() == TokenType.STRING || token.type() == TokenType.E_STRING) {
            Decoded decoded = decodeString(token);
            return decoded == null ? null : decoded.sql;
        }
        return null;
    }

    /**
     * Re-lexes the content of a string literal token with absolute positions.
     *
     * @param token the string literal token
     * @return the content tokens, or null when the token is not a supported
     * string literal or is malformed
     */
    public static List<Token> tokens(Token token) {
        if (token.type() == TokenType.DOLLAR_STRING) {
            String[] parts = dollarParts(token);
            if (parts == null) {
                return null;
            }
            String delimiter = parts[0];
            String content = parts[1];
            return SqlLexer.tokenize(content,
                    token.startOffset() + delimiter.length(),
                    token.line(),
                    token.column() + delimiter.length());
        }
        if (token.type() != TokenType.STRING && token.type() != TokenType.E_STRING) {
            return null;
        }
        Decoded decoded = decodeString(token);
        if (decoded == null) {
            return null;
        }
        if (decoded.rawStart == null) {
            return SqlLexer.tokenize(decoded.sql,
                    token.startOffset() + decoded.prefixLength,
                    token.line(),
                    token.column() + decoded.prefixLength);
        }
        List<Token> decodedTokens = SqlLexer.tokenize(decoded.sql);
        List<Token> mapped = new ArrayList<>(decodedTokens.size());
        String content = token.text().substring(decoded.prefixLength,
                token.text().length() - 1);
        for (Token fragment : decodedTokens) {
            int startIndex = fragment.startOffset();
            int endIndex = fragment.endOffset();
            if (startIndex >= decoded.rawStart.length || endIndex <= startIndex) {
                continue;
            }
            int rawStart = decoded.rawStart[startIndex];
            int rawEnd = decoded.rawEnd[Math.min(endIndex, decoded.rawStart.length) - 1];
            int absoluteStart = token.startOffset() + decoded.prefixLength + rawStart;
            int absoluteEnd = token.startOffset() + decoded.prefixLength + rawEnd;
            mapped.add(new Token(fragment.type(), content.substring(rawStart, rawEnd),
                    absoluteStart, absoluteEnd,
                    decoded.lineAt[rawStart], decoded.columnAt[rawStart]));
        }
        return List.copyOf(mapped);
    }

    private static String[] dollarParts(Token token) {
        String text = token.text();
        int secondDollar = text.indexOf('$', 1);
        if (secondDollar < 0) {
            return null;
        }
        int delimiterLength = secondDollar + 1;
        if (text.length() < delimiterLength * 2
                || !text.endsWith(text.substring(0, delimiterLength))) {
            return null;
        }
        return new String[]{
                text.substring(0, delimiterLength),
                text.substring(delimiterLength, text.length() - delimiterLength)
        };
    }

    private static Decoded decodeString(Token token) {
        String text = token.text();
        int quote = text.indexOf('\'');
        if (quote < 0 || !text.endsWith("'") || text.length() <= quote + 1) {
            return null;
        }
        boolean escaped = token.type() == TokenType.E_STRING;
        String raw = text.substring(quote + 1, text.length() - 1);
        if (!escaped && raw.indexOf('\'') < 0) {
            return new Decoded(raw, quote + 1, null, null, null, null);
        }
        StringBuilder sql = new StringBuilder(raw.length());
        List<Integer> starts = new ArrayList<>(raw.length());
        List<Integer> ends = new ArrayList<>(raw.length());
        int i = 0;
        while (i < raw.length()) {
            char current = raw.charAt(i);
            if (current == '\'') {
                if (i + 1 < raw.length() && raw.charAt(i + 1) == '\'') {
                    append(sql, starts, ends, "'", i, i + 2);
                    i += 2;
                } else {
                    append(sql, starts, ends, "'", i, i + 1);
                    i++;
                }
                continue;
            }
            if (escaped && current == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(i + 1);
                if (next == '\n') {
                    i += 2;
                    continue;
                }
                if (next == '\r') {
                    i += i + 2 < raw.length() && raw.charAt(i + 2) == '\n' ? 3 : 2;
                    continue;
                }
                int consumed = 2;
                String decoded;
                switch (next) {
                    case 'b' -> decoded = "\b";
                    case 'f' -> decoded = "\f";
                    case 'n' -> decoded = "\n";
                    case 'r' -> decoded = "\r";
                    case 't' -> decoded = "\t";
                    case '\\' -> decoded = "\\";
                    case '\'' -> decoded = "'";
                    case 'x' -> {
                        int digits = 0;
                        while (digits < 2 && i + 2 + digits < raw.length()
                                && isHex(raw.charAt(i + 2 + digits))) {
                            digits++;
                        }
                        if (digits > 0) {
                            decoded = String.valueOf((char) Integer.parseInt(
                                    raw.substring(i + 2, i + 2 + digits), 16));
                            consumed = 2 + digits;
                        } else {
                            decoded = "x";
                        }
                    }
                    case 'u', 'U' -> {
                        int width = next == 'u' ? 4 : 8;
                        if (hasHex(raw, i + 2, width)) {
                            int codePoint = Integer.parseInt(raw.substring(i + 2, i + 2 + width), 16);
                            decoded = isValidCodePoint(codePoint)
                                    ? new String(Character.toChars(codePoint)) : "";
                            consumed = 2 + width;
                        } else {
                            decoded = String.valueOf(next);
                        }
                    }
                    default -> {
                        if (next >= '0' && next <= '7') {
                            int digits = 1;
                            while (digits < 3 && i + 1 + digits < raw.length()
                                    && raw.charAt(i + 1 + digits) >= '0'
                                    && raw.charAt(i + 1 + digits) <= '7') {
                                digits++;
                            }
                            decoded = String.valueOf((char) Integer.parseInt(
                                    raw.substring(i + 1, i + 1 + digits), 8));
                            consumed = 1 + digits;
                        } else {
                            decoded = String.valueOf(next);
                        }
                    }
                }
                if (!decoded.isEmpty()) {
                    append(sql, starts, ends, decoded, i, i + consumed);
                }
                i += consumed;
                continue;
            }
            append(sql, starts, ends, String.valueOf(current), i, i + 1);
            i++;
        }
        int[] rawStart = starts.stream().mapToInt(Integer::intValue).toArray();
        int[] rawEnd = ends.stream().mapToInt(Integer::intValue).toArray();
        int[] lineAt = new int[raw.length() + 1];
        int[] columnAt = new int[raw.length() + 1];
        fillPositions(raw, token, quote + 1, lineAt, columnAt);
        return new Decoded(sql.toString(), quote + 1, rawStart, rawEnd, lineAt, columnAt);
    }

    private static boolean isHex(char character) {
        return (character >= '0' && character <= '9')
                || (character >= 'a' && character <= 'f')
                || (character >= 'A' && character <= 'F');
    }

    private static boolean hasHex(String value, int start, int width) {
        if (start + width > value.length()) {
            return false;
        }
        for (int i = start; i < start + width; i++) {
            if (!isHex(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidCodePoint(int codePoint) {
        return codePoint > 0 && Character.isValidCodePoint(codePoint)
                && (codePoint < Character.MIN_SURROGATE || codePoint > Character.MAX_SURROGATE);
    }

    private static void append(StringBuilder sql, List<Integer> starts, List<Integer> ends,
                               String decoded, int rawStart, int rawEnd) {
        sql.append(decoded);
        for (int i = 0; i < decoded.length(); i++) {
            starts.add(rawStart);
            ends.add(rawEnd);
        }
    }

    private static void fillPositions(String raw, Token token, int prefixLength,
                                      int[] lineAt, int[] columnAt) {
        int line = token.line();
        int column = token.column() + prefixLength;
        int i = 0;
        while (i < raw.length()) {
            lineAt[i] = line;
            columnAt[i] = column;
            char current = raw.charAt(i);
            if (current == '\n') {
                line++;
                column = 1;
                i++;
            } else if (current == '\r'
                    && (i + 1 >= raw.length() || raw.charAt(i + 1) != '\n')) {
                line++;
                column = 1;
                i++;
            } else {
                column++;
                if (Character.isHighSurrogate(current) && i + 1 < raw.length()
                        && Character.isLowSurrogate(raw.charAt(i + 1))) {
                    lineAt[i + 1] = line;
                    columnAt[i + 1] = column;
                    i += 2;
                } else {
                    i++;
                }
            }
        }
        lineAt[raw.length()] = line;
        columnAt[raw.length()] = column;
    }

    private record Decoded(String sql, int prefixLength, int[] rawStart, int[] rawEnd,
                           int[] lineAt, int[] columnAt) {
    }
}
