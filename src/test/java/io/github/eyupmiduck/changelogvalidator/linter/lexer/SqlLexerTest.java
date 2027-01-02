package io.github.eyupmiduck.changelogvalidator.linter.lexer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link SqlLexer}: it classifies each supported lexical form, keeps
 * the token stream lossless, tracks positions, recognises Liquibase
 * formatted-SQL directives, and reports unclassifiable input as
 * {@link TokenType#ERROR} instead of skipping it.
 */
class SqlLexerTest {

    private static Stream<Arguments> singleTokenForms() {
        return Stream.of(
                Arguments.of(" ", TokenType.WHITESPACE),
                Arguments.of("-- plain", TokenType.LINE_COMMENT),
                Arguments.of("/* plain */", TokenType.BLOCK_COMMENT),
                Arguments.of("'a''b'", TokenType.STRING),
                Arguments.of("B'1010'", TokenType.STRING),
                Arguments.of("X'1f'", TokenType.STRING),
                Arguments.of("E'a\\'b'", TokenType.E_STRING),
                Arguments.of("$$a;b$$", TokenType.DOLLAR_STRING),
                Arguments.of("$tag$a;b$tag$", TokenType.DOLLAR_STRING),
                Arguments.of("\"Col\"", TokenType.QUOTED_IDENTIFIER),
                Arguments.of("$1", TokenType.PARAMETER),
                Arguments.of("3.14", TokenType.NUMBER),
                Arguments.of(".5", TokenType.NUMBER),
                Arguments.of("5.", TokenType.NUMBER),
                Arguments.of("1e10", TokenType.NUMBER),
                Arguments.of("1E+3", TokenType.NUMBER),
                Arguments.of("0x1f", TokenType.NUMBER),
                Arguments.of("0o17", TokenType.NUMBER),
                Arguments.of("0b1010", TokenType.NUMBER),
                Arguments.of("1.5e-3", TokenType.NUMBER),
                Arguments.of("1_000", TokenType.NUMBER),
                Arguments.of("1_000.5", TokenType.NUMBER),
                Arguments.of("1.5e-3_0", TokenType.NUMBER),
                Arguments.of("0x1_f", TokenType.NUMBER),
                Arguments.of("0o1_7", TokenType.NUMBER),
                Arguments.of("0b1_0", TokenType.NUMBER),
                Arguments.of("e'a'", TokenType.E_STRING),
                Arguments.of("b'1'", TokenType.STRING),
                Arguments.of("x'f'", TokenType.STRING),
                Arguments.of("$$$$", TokenType.DOLLAR_STRING),
                Arguments.of("\"a\"\"b\"", TokenType.QUOTED_IDENTIFIER),
                Arguments.of("select", TokenType.WORD),
                Arguments.of("::", TokenType.OPERATOR),
                Arguments.of("->>", TokenType.OPERATOR),
                Arguments.of("@>", TokenType.OPERATOR),
                Arguments.of("`", TokenType.OPERATOR),
                Arguments.of("(", TokenType.PUNCTUATION),
                Arguments.of(")", TokenType.PUNCTUATION),
                Arguments.of("[", TokenType.PUNCTUATION),
                Arguments.of("]", TokenType.PUNCTUATION),
                Arguments.of(",", TokenType.PUNCTUATION),
                Arguments.of(".", TokenType.PUNCTUATION),
                Arguments.of("..", TokenType.PUNCTUATION),
                Arguments.of(";", TokenType.PUNCTUATION));
    }

    private static Stream<Arguments> directiveLines() {
        return Stream.of(
                Arguments.of("--liquibase formatted sql", TokenType.DIRECTIVE),
                Arguments.of("--changeset me:1", TokenType.DIRECTIVE),
                Arguments.of("--rollback DROP TABLE t", TokenType.DIRECTIVE),
                Arguments.of("--preconditions onFail:HALT", TokenType.DIRECTIVE),
                Arguments.of("--property name:value", TokenType.DIRECTIVE),
                Arguments.of("--comment note", TokenType.DIRECTIVE),
                Arguments.of("-- spaced", TokenType.LINE_COMMENT));
    }

    private static Stream<Arguments> unterminatedInputs() {
        return Stream.of(
                Arguments.of("'abc"),
                Arguments.of("E'abc\\'"),
                Arguments.of("$$abc"),
                Arguments.of("$tag$abc"),
                Arguments.of("/* abc"),
                Arguments.of("\"abc"));
    }

    /**
     * Each supported lexical form is produced as a single token of the expected
     * type.
     */
    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("singleTokenForms")
    void classifiesSingleTokenForms(String sql, TokenType expected) {
        List<Token> tokens = SqlLexer.tokenize(sql);

        assertEquals(1, tokens.size());
        assertEquals(expected, tokens.getFirst().type());
    }

    /**
     * An empty input has no tokens.
     */
    @Test
    void handlesEmptyInput() {
        assertTrue(SqlLexer.tokenize("").isEmpty());
    }

    /**
     * Every whitespace character forms a single whitespace token.
     */
    @Test
    void classifiesAllWhitespaceKinds() {
        List<Token> tokens = SqlLexer.tokenize("\t\r\f\u000B");

        assertEquals(1, tokens.size());
        assertEquals(TokenType.WHITESPACE, tokens.getFirst().type());
    }

    /**
     * A string prefix that is not followed by a quote is an ordinary word.
     */
    @Test
    void treatsPrefixWithoutQuoteAsWord() {
        List<Token> tokens = SqlLexer.tokenize("E x").stream().filter(t -> !t.isTrivia()).toList();

        assertEquals(TokenType.WORD, tokens.get(0).type());
        assertEquals("E", tokens.get(0).text());
        assertEquals(TokenType.WORD, tokens.get(1).type());
    }

    /**
     * An exponent marker without exponent digits ends the number before the
     * marker.
     */
    @Test
    void treatsTrailingExponentMarkerAsWord() {
        List<Token> tokens = SqlLexer.tokenize("1e").stream().filter(t -> !t.isTrivia()).toList();

        assertEquals(TokenType.NUMBER, tokens.get(0).type());
        assertEquals("1", tokens.get(0).text());
        assertEquals(TokenType.WORD, tokens.get(1).type());
        assertEquals("e", tokens.get(1).text());
    }

    /**
     * A lone dollar sign is an error, not a skipped character.
     */
    @Test
    void reportsLoneDollarAsError() {
        List<Token> tokens = SqlLexer.tokenize("$");

        assertEquals(1, tokens.size());
        assertEquals(TokenType.ERROR, tokens.getFirst().type());
    }

    /**
     * Every formatted-SQL directive keyword is recognised, but the same word
     * after a space is an ordinary comment.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("directiveLines")
    void recognisesEveryDirectiveKeyword(String sql, TokenType expected) {
        List<Token> tokens = SqlLexer.tokenize(sql);

        assertEquals(1, tokens.size());
        assertEquals(expected, tokens.getFirst().type());
    }

    /**
     * A line comment runs to the end of the input when there is no newline.
     */
    @Test
    void handlesLineCommentAtEndOfInput() {
        List<Token> tokens = SqlLexer.tokenize("--x");

        assertEquals(1, tokens.size());
        assertEquals(TokenType.LINE_COMMENT, tokens.getFirst().type());
        assertEquals("--x", tokens.getFirst().text());
    }

    /**
     * Concatenating the token texts reproduces the input exactly.
     */
    @Test
    void isLossless() {
        String sql = """
                CREATE OR REPLACE FUNCTION ddl_utils.f() RETURNS void AS $$
                BEGIN
                    RAISE NOTICE 'a;b';
                END;
                $$ LANGUAGE plpgsql;
                """;

        List<Token> tokens = SqlLexer.tokenize(sql);

        assertEquals(sql, tokens.stream().map(Token::text).reduce("", String::concat));
    }

    /**
     * The first character of each token is located by one-based line and column.
     */
    @Test
    void tracksLineAndColumn() {
        List<Token> tokens = SqlLexer.tokenize("select\n  x");

        assertEquals(3, tokens.size());
        assertEquals(1, tokens.get(0).line());
        assertEquals(1, tokens.get(0).column());
        assertEquals(1, tokens.get(1).line());
        assertEquals(7, tokens.get(1).column());
        assertEquals(2, tokens.get(2).line());
        assertEquals(3, tokens.get(2).column());
    }

    /**
     * Block comments nest, so the whole construct is a single comment token.
     */
    @Test
    void recognisesNestedBlockComments() {
        List<Token> tokens = SqlLexer.tokenize("/* a /* b */ c */");

        assertEquals(1, tokens.size());
        assertEquals(TokenType.BLOCK_COMMENT, tokens.getFirst().type());
        assertEquals("/* a /* b */ c */", tokens.getFirst().text());
    }

    /**
     * Liquibase formatted-SQL directives immediately after the marker are
     * directives, while an ordinary comment is not.
     */
    @Test
    void recognisesLiquibaseDirectives() {
        String sql = """
                --liquibase formatted sql
                --changeset me:1 runInTransaction:false
                CREATE INDEX CONCURRENTLY idx ON t (c);
                --rollback DROP INDEX CONCURRENTLY idx;
                -- note
                """;

        List<Token> tokens = SqlLexer.tokenize(sql);
        List<Token> directives = tokens.stream().filter(t -> t.type() == TokenType.DIRECTIVE).toList();
        List<Token> comments = tokens.stream().filter(t -> t.type() == TokenType.LINE_COMMENT).toList();

        assertEquals(3, directives.size());
        assertEquals("--changeset me:1 runInTransaction:false", directives.get(1).text());
        assertEquals(1, comments.size());
        assertEquals("-- note", comments.getFirst().text());
    }

    /**
     * A supplementary character is one ERROR token and counts as one column, so
     * later tokens on the line are not shifted.
     */
    @Test
    void keepsASupplementaryCharacterInOneErrorToken() {
        List<Token> tokens = SqlLexer.tokenize("😀 x");

        assertEquals(TokenType.ERROR, tokens.getFirst().type());
        assertEquals("😀", tokens.getFirst().text());
        Token word = tokens.stream().filter(token -> token.type() == TokenType.WORD).findFirst().orElseThrow();
        assertEquals(3, word.column());
    }

    /**
     * U+FEFF is horizontal whitespace for directive recognition, so a BOM before
     * a line or between {@code --} and the directive word does not hide a
     * formatted-SQL directive.
     */
    @Test
    void acceptsBomAsDirectiveWhitespace() {
        for (String sql : List.of("\uFEFF--changeset me:1", "--\uFEFFchangeset me:1")) {
            List<Token> tokens = SqlLexer.tokenize(sql);
            assertTrue(tokens.stream().anyMatch(token -> token.type() == TokenType.DIRECTIVE), sql);
        }
    }

    /**
     * A directive marker is only a DIRECTIVE at the start of a line; in a
     * trailing comment it is ordinary commentary.
     */
    @Test
    void treatsATrailingDirectiveMarkerAsAComment() {
        List<Token> tokens = SqlLexer.tokenize("SELECT 1 -- rollback re-insert rows");

        assertEquals(TokenType.LINE_COMMENT, tokens.getLast().type());
        assertTrue(tokens.stream().noneMatch(token -> token.type() == TokenType.DIRECTIVE));
    }

    /**
     * A dollar-quoted routine body is one token, so the semicolons and quotes
     * inside it are not statement boundaries.
     */
    @Test
    void keepsRoutineBodyAsOneDollarString() {
        String sql = """
                CREATE FUNCTION f() RETURNS void AS $$
                BEGIN
                    PERFORM 1; PERFORM 'x';
                END;
                $$ LANGUAGE plpgsql;
                """;

        List<Token> tokens = SqlLexer.tokenize(sql);
        List<Token> bodies = tokens.stream().filter(t -> t.type() == TokenType.DOLLAR_STRING).toList();

        assertEquals(1, bodies.size());
        assertTrue(bodies.getFirst().text().contains("PERFORM 1;"));
        assertTrue(bodies.getFirst().text().startsWith("$$"));
    }

    /**
     * A parameter is not a dollar quote, and a string prefix is only recognised
     * at the start of a token.
     */
    @Test
    void distinguishesParametersAndPrefixes() {
        List<Token> tokens = SqlLexer.tokenize("$1 numb'x' B'101'").stream()
                .filter(token -> !token.isTrivia())
                .toList();

        assertEquals(4, tokens.size());
        assertEquals(TokenType.PARAMETER, tokens.get(0).type());
        assertEquals(TokenType.WORD, tokens.get(1).type());
        assertEquals("numb", tokens.get(1).text());
        assertEquals(TokenType.STRING, tokens.get(2).type());
        assertEquals("'x'", tokens.get(2).text());
        assertEquals(TokenType.STRING, tokens.get(3).type());
        assertEquals("B'101'", tokens.get(3).text());
    }

    /**
     * Unterminated strings, dollar quotes, comments and identifiers are reported
     * as a single error token spanning to the end of the input.
     */
    @ParameterizedTest(name = "unterminated: {0}")
    @MethodSource("unterminatedInputs")
    void reportsUnterminatedConstructsAsError(String sql) {
        List<Token> tokens = SqlLexer.tokenize(sql);

        assertEquals(1, tokens.size());
        assertEquals(TokenType.ERROR, tokens.getFirst().type());
        assertEquals(0, tokens.getFirst().startOffset());
        assertEquals(sql.length(), tokens.getFirst().endOffset());
    }

    /**
     * A character that cannot start any token is an error token, not a skip.
     */
    @Test
    void reportsUnknownCharacterAsError() {
        List<Token> tokens = SqlLexer.tokenize("a { b");

        assertEquals(5, tokens.size());
        assertEquals(TokenType.ERROR, tokens.get(2).type());
        assertEquals("{", tokens.get(2).text());
    }

    /**
     * A token requires a type and text.
     */
    @Test
    void rejectsNullComponents() {
        assertThrows(NullPointerException.class, () -> new Token(null, "x", 0, 1, 1, 1));
        assertThrows(NullPointerException.class, () -> new Token(TokenType.WORD, null, 0, 1, 1, 1));
    }

    /**
     * A token must have a coherent offset span and one-based location.
     */
    @Test
    void rejectsInvalidSpansAndLocations() {
        assertThrows(IllegalArgumentException.class, () -> new Token(TokenType.WORD, "x", -1, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Token(TokenType.WORD, "x", 1, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Token(TokenType.WORD, "xy", 0, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Token(TokenType.WORD, "x", 0, 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Token(TokenType.WORD, "x", 0, 1, 1, 0));
        assertThrows(NullPointerException.class,
                () -> new Token(TokenType.WORD, "x", 0, 1, 1, 1).matchesKeyword(null));
    }

    /**
     * Keyword matching is case-insensitive and only applies to bare words.
     */
    @Test
    void matchesKeywordsIgnoringCase() {
        Token keyword = SqlLexer.tokenize("CREATE").getFirst();
        Token identifier = SqlLexer.tokenize("\"CREATE\"").getFirst();

        assertTrue(keyword.matchesKeyword("create"));
        assertFalse(identifier.matchesKeyword("create"));
    }

    /**
     * A radix literal consumes only valid digits for its radix, so an invalid
     * suffix is a separate token instead of being merged into one NUMBER.
     */
    @Test
    void stopsRadixLiteralsAtInvalidDigits() {
        List<Token> hex = SqlLexer.tokenize("0xZZ");
        assertEquals("0x", hex.get(0).text());
        assertEquals(TokenType.NUMBER, hex.get(0).type());
        assertEquals("ZZ", hex.get(1).text());

        List<Token> binary = SqlLexer.tokenize("0b12");
        assertEquals("0b1", binary.get(0).text());
        assertEquals("2", binary.get(1).text());
    }

    /**
     * An underscore is a numeric separator only between digits, so an invalid
     * trailing or doubled separator ends the number token.
     */
    @Test
    void stopsNumericSeparatorsAtInvalidPositions() {
        List<Token> tokens = SqlLexer.tokenize("1_ 1__0").stream()
                .filter(token -> !token.isTrivia())
                .toList();

        assertEquals("1", tokens.get(0).text());
        assertEquals(TokenType.WORD, tokens.get(1).type());
        assertEquals("_", tokens.get(1).text());
        assertEquals("1", tokens.get(2).text());
        assertEquals("__0", tokens.get(3).text());
    }

    /**
     * A line comment terminates at a bare carriage return as well as a newline.
     */
    @Test
    void terminatesLineCommentsAtCarriageReturn() {
        List<Token> tokens = SqlLexer.tokenize("-- note\rSELECT 1");

        assertEquals(TokenType.LINE_COMMENT, tokens.getFirst().type());
        assertEquals("-- note", tokens.getFirst().text());
        assertTrue(tokens.stream().anyMatch(token -> token.matchesKeyword("SELECT")));
    }

    /**
     * An operator run stops before a comment opener, so the comment remains
     * trivia rather than being swallowed into an operator token.
     */
    @Test
    void stopsOperatorsBeforeComments() {
        List<Token> suffix = SqlLexer.tokenize("+/*comment*/1");
        assertEquals(TokenType.OPERATOR, suffix.get(0).type());
        assertEquals("+", suffix.get(0).text());
        assertEquals(TokenType.BLOCK_COMMENT, suffix.get(1).type());

        List<Token> line = SqlLexer.tokenize("/-- note\nSELECT 1");
        assertEquals(TokenType.OPERATOR, line.get(0).type());
        assertEquals("/", line.get(0).text());
        assertEquals(TokenType.LINE_COMMENT, line.get(1).type());
    }

    /**
     * A bare carriage return is a line break, so positions after it are on the
     * next line.
     */
    @Test
    void treatsBareCarriageReturnAsALineBreak() {
        List<Token> tokens = SqlLexer.tokenize("SELECT 1\rFROM t");
        Token from = tokens.stream().filter(token -> token.matchesKeyword("FROM")).findFirst().orElseThrow();

        assertEquals(2, from.line());
        assertEquals(1, from.column());
    }

    /**
     * A CRLF line break is one line break, so tokens after it carry the next
     * line number and the column counts from one on that line.
     */
    @Test
    void treatsCrlfAsOneLineBreak() {
        List<Token> tokens = SqlLexer.tokenize("SELECT 1\r\nFROM t\r\n  x");
        Token from = tokens.stream().filter(token -> token.matchesKeyword("FROM")).findFirst().orElseThrow();
        Token x = tokens.stream().filter(token -> token.matchesKeyword("x")).findFirst().orElseThrow();

        assertEquals(2, from.line());
        assertEquals(1, from.column());
        assertEquals(3, x.line());
        assertEquals(3, x.column());
    }

    /**
     * Unicode-escape strings and identifiers are tokenized as their plain forms;
     * the optional UESCAPE clause is separate and the escapes stay literal.
     */
    @Test
    void recognisesUnicodeEscapeForms() {
        List<Token> string = SqlLexer.tokenize("U&'abc'");
        assertEquals(1, string.size());
        assertEquals(TokenType.STRING, string.getFirst().type());
        assertEquals("U&'abc'", string.getFirst().text());

        List<Token> identifier = SqlLexer.tokenize("U&\"col\"");
        assertEquals(1, identifier.size());
        assertEquals(TokenType.QUOTED_IDENTIFIER, identifier.getFirst().type());
        assertEquals("col", identifier.getFirst().identifier());

        List<Token> withEscape = SqlLexer.tokenize("U&\"d\\0061t\" UESCAPE '\\'");
        assertEquals(TokenType.QUOTED_IDENTIFIER, withEscape.get(0).type());
        assertEquals("d\\0061t", withEscape.get(0).identifier());
        assertEquals(TokenType.WORD, withEscape.get(2).type());
        assertEquals("UESCAPE", withEscape.get(2).text());
    }

    /**
     * A formatted-SQL directive may be written with whitespace after the marker.
     */
    @Test
    void recognisesDirectivesWithWhitespace() {
        assertEquals(TokenType.DIRECTIVE, SqlLexer.tokenize("-- changeset me:1").getFirst().type());
        assertEquals(TokenType.DIRECTIVE, SqlLexer.tokenize("--\trollback DROP TABLE t").getFirst().type());
    }

    /**
     * A PL/pgSQL range keeps its two dots as one punctuation token, so adding
     * whitespace around the range does not retokenise adjacent numbers.
     */
    @Test
    void keepsPlpgsqlRangeSeparateFromAdjacentNumbers() {
        List<Token> compact = SqlLexer.tokenize("1..10").stream()
                .filter(token -> !token.isTrivia())
                .toList();
        List<Token> spaced = SqlLexer.tokenize("1 .. 10").stream()
                .filter(token -> !token.isTrivia())
                .toList();

        assertEquals(List.of("1", "..", "10"), compact.stream().map(Token::text).toList());
        assertEquals(List.of(TokenType.NUMBER, TokenType.PUNCTUATION, TokenType.NUMBER),
                compact.stream().map(Token::type).toList());
        assertEquals(compact.stream().map(token -> token.type() + ":" + token.text()).toList(),
                spaced.stream().map(token -> token.type() + ":" + token.text()).toList());
    }
}
