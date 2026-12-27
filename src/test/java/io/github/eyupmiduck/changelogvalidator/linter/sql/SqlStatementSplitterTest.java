package io.github.eyupmiduck.changelogvalidator.linter.sql;

import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link SqlStatementSplitter}: it splits on the delimiter only at the
 * top level, respects strings, dollar-quoted bodies, quoted identifiers and
 * comments, honours {@code splitStatements}/{@code endDelimiter}, strips
 * comments, and reports offsets.
 */
class SqlStatementSplitterTest {

    private static Stream<Arguments> opaqueDelimiterInputs() {
        return Stream.of(
                Arguments.of("SELECT 'a;b'"),
                Arguments.of("SELECT $$x;y$$"),
                Arguments.of("SELECT $tag$x;y$tag$"),
                Arguments.of("SELECT \"a;b\""),
                Arguments.of("SELECT /* a;b */ 1"),
                Arguments.of("-- a;b\nSELECT 1"));
    }

    private static Stream<String> lineEndings() {
        return Stream.of("\n", "\r\n", "\r");
    }

    /**
     * Statements separated by {@code ;} are returned without the delimiter.
     */
    @Test
    void splitsOnSemicolons() {
        List<SqlStatement> statements = SqlStatementSplitter.split("SELECT 1; SELECT 2;");

        assertEquals(2, statements.size());
        assertEquals("SELECT 1", statements.get(0).text());
        assertEquals("SELECT 2", statements.get(1).text());
    }

    /**
     * Splitting with an already-lexed token list is equivalent to the
     * string overload, so a caller that also needs the tokens can pass them in.
     */
    @Test
    void reusesAnAlreadyLexedTokenList() {
        String sql = "CREATE INDEX CONCURRENTLY i ON t (c); SELECT 1;";

        List<SqlStatement> statements = SqlStatementSplitter.split(sql,
                SqlLexer.tokenize(sql), true, ";", true);

        assertEquals(SqlStatementSplitter.split(sql), statements);
    }

    /**
     * A delimiter inside a string, dollar-quoted body, quoted identifier or
     * comment does not end a statement.
     *
     * @param sql a single SQL statement containing a non-top-level delimiter
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("opaqueDelimiterInputs")
    void doesNotSplitInsideOpaqueRegions(String sql) {
        assertEquals(1, SqlStatementSplitter.split(sql).size());
    }

    /**
     * A dollar-quoted routine body with semicolons is a single statement.
     */
    @Test
    void treatsRoutineBodyAsOneStatement() {
        String sql = """
                CREATE FUNCTION f() RETURNS void AS $$
                BEGIN
                    PERFORM 1; PERFORM 2;
                END;
                $$ LANGUAGE plpgsql;
                """;

        List<SqlStatement> statements = SqlStatementSplitter.split(sql);

        assertEquals(1, statements.size());
        assertTrue(statements.getFirst().text().contains("PERFORM 1; PERFORM 2;"));
    }

    /**
     * A final statement without a trailing delimiter is still returned.
     */
    @Test
    void handlesTrailingStatementWithoutDelimiter() {
        List<SqlStatement> statements = SqlStatementSplitter.split("SELECT 1");

        assertEquals(1, statements.size());
        assertEquals("SELECT 1", statements.getFirst().text());
    }

    /**
     * Empty fragments, whitespace and comment-only fragments are not statements.
     */
    @Test
    void skipsEmptyStatements() {
        assertEquals(0, SqlStatementSplitter.split("").size());
        assertEquals(0, SqlStatementSplitter.split("   ").size());
        assertEquals(0, SqlStatementSplitter.split("-- just a comment").size());
        assertEquals(1, SqlStatementSplitter.split(";; SELECT 1 ;;").size());
    }

    /**
     * With {@code splitStatements=false} the whole input is one statement.
     */
    @Test
    void doesNotSplitWhenSplitStatementsIsFalse() {
        List<SqlStatement> statements = SqlStatementSplitter.split("SELECT 1; SELECT 2;", false, ";", true);

        assertEquals(1, statements.size());
        assertEquals("SELECT 1; SELECT 2;", statements.getFirst().text());
    }

    /**
     * An absent delimiter uses Liquibase's implicit default: semicolons plus a
     * line containing only GO or /, while an explicit semicolon does not split
     * on GO or /.
     */
    @Test
    void absentEndDelimiterSplitsOnSemicolonGoAndSlash() {
        assertEquals(2, SqlStatementSplitter.split("SELECT 1; SELECT 2", true, null, true).size());
        assertEquals(2, SqlStatementSplitter.split("SELECT 1\nGO\nSELECT 2", true, null, true).size());
        assertEquals(2, SqlStatementSplitter.split("SELECT 1\n/\nSELECT 2", true, null, true).size());
        assertEquals(1, SqlStatementSplitter.split("SELECT 1\n/\nSELECT 2", true, ";", true).size());
        assertEquals(1, SqlStatementSplitter.split("SELECT 1\nGO\nSELECT 2", true, ";", true).size());
    }

    /**
     * A SQL-standard BEGIN ATOMIC body is one statement even though its body
     * contains semicolons, while BEGIN TRANSACTION is not treated as a body.
     */
    @Test
    void keepsBeginEndBodiesAsOneStatement() {
        String beginAtomic = "CREATE FUNCTION f() RETURNS int LANGUAGE sql BEGIN ATOMIC SELECT 1; SELECT 2; END;";
        assertEquals(1, SqlStatementSplitter.split(beginAtomic, true, null, true).size());

        assertEquals(3, SqlStatementSplitter.split("BEGIN TRANSACTION; SELECT 1; COMMIT;",
                true, null, true).size());
    }

    /**
     * A CASE expression inside BEGIN ATOMIC ends at its own END, not at the end
     * of the routine body, so the body remains one statement.
     */
    @Test
    void keepsCaseExpressionsInsideBeginAtomicAsOneStatement() {
        String sql = "CREATE FUNCTION f() RETURNS int LANGUAGE sql BEGIN ATOMIC"
                + " SELECT CASE WHEN true THEN 1 ELSE 2 END; SELECT 3; END;";

        List<SqlStatement> statements = SqlStatementSplitter.split(sql);

        assertEquals(1, statements.size());
        assertTrue(statements.getFirst().text().contains("SELECT 3"));
    }

    /**
     * An explicit end delimiter replaces the implicit BEGIN ... END suppression;
     * semicolons inside a BEGIN ATOMIC body split when the caller asks for an
     * explicit semicolon delimiter.
     */
    @Test
    void explicitSemicolonDelimiterDisablesBeginEndSuppression() {
        String sql = "CREATE FUNCTION f() RETURNS int LANGUAGE sql"
                + " BEGIN ATOMIC SELECT 1; SELECT 2; END;";

        assertEquals(3, SqlStatementSplitter.split(sql, true, ";", true).size());
        assertEquals(1, SqlStatementSplitter.split(sql, true, null, true).size());
    }

    /**
     * Transaction-control BEGIN forms are not an opening BEGIN ... END block;
     * a punctuation or EOF after BEGIN is an exception too.
     */
    @Test
    void doesNotTreatTransactionBeginFormsAsBlockOpeners() {
        assertEquals(1, SqlStatementSplitter.split("BEGIN;").size());
        assertEquals(1, SqlStatementSplitter.split("BEGIN WORK;").size());
        assertEquals(1, SqlStatementSplitter.split("BEGIN").size());
        assertEquals(2, SqlStatementSplitter.split("BEGIN; SELECT 1;").size());
        assertEquals(2, SqlStatementSplitter.split("BEGIN WORK; SELECT 1;").size());
    }

    /**
     * An explicit delimiter replaces the default. A word delimiter is honoured
     * only at the end of its line, matching Liquibase.
     */
    @Test
    void honoursCustomEndDelimiter() {
        List<SqlStatement> statements = SqlStatementSplitter.split("SELECT 1 GO\nSELECT 2 go", true, "GO", true);

        assertEquals(2, statements.size());
        assertEquals("SELECT 1", statements.get(0).text());
        assertEquals("SELECT 2", statements.get(1).text());
    }

    /**
     * An empty delimiter disables splitting, like {@code splitStatements=false}.
     */
    @Test
    void disablesSplittingForEmptyDelimiter() {
        List<SqlStatement> statements = SqlStatementSplitter.split("SELECT 1; SELECT 2;", true, "", true);

        assertEquals(1, statements.size());
        assertEquals("SELECT 1; SELECT 2;", statements.getFirst().text());
    }

    /**
     * Comments are stripped from the statement text by default and kept when
     * requested.
     */
    @Test
    void stripsCommentsWhenRequested() {
        String sql = "SELECT -- inner\n 1;";

        String stripped = SqlStatementSplitter.split(sql, true, ";", true).getFirst().text();
        String kept = SqlStatementSplitter.split(sql, true, ";", false).getFirst().text();

        assertFalse(stripped.contains("-- inner"));
        assertTrue(kept.contains("-- inner"));
    }

    /**
     * Liquibase directives are trivia and never become statements.
     */
    @Test
    void ignoresLiquibaseDirectives() {
        String sql = """
                --liquibase formatted sql
                --changeset me:1 runInTransaction:false
                --comment adding an index concurrently
                CREATE INDEX CONCURRENTLY idx ON t (c);
                --rollback DROP INDEX CONCURRENTLY idx;
                """;

        List<SqlStatement> statements = SqlStatementSplitter.split(sql);

        assertEquals(1, statements.size());
        assertEquals("CREATE INDEX CONCURRENTLY idx ON t (c)", statements.getFirst().text());
    }

    /**
     * A delimited statement's end offset is its last non-trivia token, not the
     * delimiter or any trailing comment.
     */
    @Test
    void usesTheLastTokenForDelimitedOffsets() {
        SqlStatement statement = SqlStatementSplitter.split("SELECT 1 /*c*/;", true, ";", false).getFirst();

        assertEquals("SELECT 1", statement.text());
        assertEquals(8, statement.endOffset());
    }

    /**
     * A word delimiter only splits when it ends its line; an identifier named GO
     * inside a statement is not a delimiter.
     */
    @Test
    void requiresWordDelimitersAtEndOfLine() {
        assertEquals(1, SqlStatementSplitter.split("SELECT go FROM t", true, "GO", true).size());
        assertEquals(2, SqlStatementSplitter.split("SELECT 1 GO\nSELECT 2", true, "GO", true).size());
    }

    /**
     * Statements carry the offsets of their first and last non-trivia tokens.
     */
    @Test
    void tracksOffsets() {
        List<SqlStatement> statements = SqlStatementSplitter.split("SELECT 1; SELECT 2");

        assertEquals(0, statements.get(0).startOffset());
        assertEquals(8, statements.get(0).endOffset());
        assertEquals(10, statements.get(1).startOffset());
        assertEquals(18, statements.get(1).endOffset());
    }

    /**
     * Stripping a comment must not fuse the tokens on either side.
     */
    @Test
    void strippingCommentsDoesNotFuseTokens() {
        assertEquals("SELECT 1", SqlStatementSplitter.split("SELECT/*c*/1").getFirst().text());
        assertEquals("SELECT a b", SqlStatementSplitter.split("SELECT a/*c*/b").getFirst().text());
        assertEquals("'a' 'b'", SqlStatementSplitter.split("'a'/*c*/'b'").getFirst().text());
    }

    /**
     * An operator delimiter splits when it is the only non-trivia token on its
     * line.
     */
    @Test
    void splitsOnOperatorDelimiterAloneOnALine() {
        List<SqlStatement> statements = SqlStatementSplitter.split("SELECT 1\n/\nSELECT 2\n/", true, "/", true);

        assertEquals(2, statements.size());
        assertEquals("SELECT 1", statements.get(0).text());
        assertEquals("SELECT 2", statements.get(1).text());
    }

    /**
     * A division operator is not a delimiter, so {@code /} does not split an
     * expression or a trailing operator.
     */
    @Test
    void doesNotSplitOnDivisionOperator() {
        assertEquals(1, SqlStatementSplitter.split("SELECT a/b", true, "/", true).size());
        assertEquals(1, SqlStatementSplitter.split("SELECT 1 /\nSELECT 2", true, "/", true).size());
    }

    /**
     * A dollar-quote delimiter splits on a line that contains only the
     * delimiter, even though the lexer sees a dollar-quoted body as one token.
     */
    @Test
    void splitsOnDollarQuoteDelimiter() {
        List<SqlStatement> statements = SqlStatementSplitter.split(
                "SELECT 1\n$$\nSELECT 2\n$$", true, "$$", true);

        assertEquals(2, statements.size());
        assertEquals("SELECT 1", statements.get(0).text());
        assertEquals("SELECT 2", statements.get(1).text());
    }

    /**
     * Dollar-quote delimiter splitting handles LF, CRLF and CR line endings the
     * same way, and keeps the line scan and lexer line counters in agreement.
     */
    @ParameterizedTest(name = "line ending {0}")
    @MethodSource("lineEndings")
    void splitsOnDollarQuoteDelimiterWithEveryLineEnding(String lineEnding) {
        String sql = String.join(lineEnding, "SELECT 1", "$$", "SELECT 2", "$$", "SELECT 3");

        List<SqlStatement> statements = SqlStatementSplitter.split(sql, true, "$$", true);

        assertEquals(3, statements.size(), statements.toString());
        assertEquals("SELECT 1", statements.get(0).text());
        assertEquals("SELECT 2", statements.get(1).text());
        assertEquals("SELECT 3", statements.get(2).text());
        assertEquals(sql.indexOf("SELECT 3"), statements.get(2).startOffset());
    }

    /**
     * With a dollar-quote delimiter, the token list returned with the split has
     * real tokens inside every statement span, not one phantom dollar string
     * spanning the delimiter lines.
     */
    @Test
    void returnsTokensForEveryDollarQuoteDelimitedStatement() {
        String sql = "CREATE TABLE a (id int)\n$$\nCREATE INDEX CONCURRENTLY i ON a (id)\n$$\n";
        List<Token> lexed = SqlLexer.tokenize(sql);
        SqlStatementSplitter.SplitResult result = SqlStatementSplitter.splitWithTokens(
                sql, lexed, true, "$$", true);

        assertEquals(2, result.statements().size());
        List<Token> second = io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenWords.within(
                result.tokens(), result.statements().get(1).startOffset(),
                result.statements().get(1).endOffset());
        assertEquals(List.of("CREATE", "INDEX", "CONCURRENTLY", "i", "ON", "a", "(", "id", ")"),
                second.stream().map(Token::text).toList());
        assertEquals(3, second.getFirst().line());
    }

    /**
     * A tagged dollar-quote delimiter is supported too.
     */
    @Test
    void splitsOnTaggedDollarQuoteDelimiter() {
        List<SqlStatement> statements = SqlStatementSplitter.split(
                "SELECT 1\n$body$\nSELECT 2\n$body$", true, "$body$", true);

        assertEquals(2, statements.size());
        assertEquals("SELECT 1", statements.get(0).text());
        assertEquals("SELECT 2", statements.get(1).text());
    }

    /**
     * A routine body is kept as one statement when its closing delimiter shares
     * a line with the trailing clause, and the final delimiter line splits.
     */
    @Test
    void keepsARoutineBodyWithADollarQuoteDelimiter() {
        String sql = """
                CREATE FUNCTION f() RETURNS void AS $$
                BEGIN
                    PERFORM 1;
                END;
                $$ LANGUAGE plpgsql;
                $$
                SELECT 1
                $$
                """;

        List<SqlStatement> statements = SqlStatementSplitter.split(sql, true, "$$", true);

        assertEquals(2, statements.size());
        assertTrue(statements.get(0).text().startsWith("CREATE FUNCTION f()"));
        assertTrue(statements.get(0).text().contains("PERFORM 1;"));
        assertEquals("SELECT 1", statements.get(1).text());
    }

    /**
     * A delimiter line inside a multi-line string or block comment is not a
     * statement delimiter.
     */
    @Test
    void ignoresDollarQuoteDelimiterInsideOpaqueRegions() {
        String inString = """
                SELECT 'a
                $$
                b'
                $$
                SELECT 2
                $$""";
        List<SqlStatement> stringStatements = SqlStatementSplitter.split(inString, true, "$$", true);
        assertEquals(2, stringStatements.size(), stringStatements.toString());
        assertTrue(stringStatements.get(0).text().contains("$$"));
        assertEquals("SELECT 2", stringStatements.get(1).text());

        String inComment = """
                /*
                $$
                */
                $$
                SELECT 1
                $$""";
        List<SqlStatement> commentStatements = SqlStatementSplitter.split(inComment, true, "$$", true);
        assertEquals(1, commentStatements.size(), commentStatements.toString());
        assertEquals("SELECT 1", commentStatements.getFirst().text());
    }

    /**
     * A comment-only segment between dollar-quote delimiters is not a statement,
     * even when comments are kept.
     */
    @Test
    void skipsACommentOnlySegmentWithADollarQuoteDelimiter() {
        String sql = "SELECT 1\n$$\n-- done\n$$\nSELECT 2\n$$";

        List<SqlStatement> statements = SqlStatementSplitter.split(sql, true, "$$", false);

        assertEquals(2, statements.size(), statements.toString());
        assertEquals("SELECT 1", statements.get(0).text());
        assertEquals("SELECT 2", statements.get(1).text());
    }

    /**
     * A comment inside a dollar-quote-delimited segment is stripped from the
     * statement text, because the segment is re-lexed rather than read through
     * the full token stream's phantom dollar-quoted string.
     */
    @Test
    void stripsCommentsInsideADollarQuoteDelimitedSegment() {
        String sql = "SELECT 1\n$$\n-- DROP TABLE x\nSELECT 2\n$$";

        List<SqlStatement> statements = SqlStatementSplitter.split(sql, true, "$$", true);

        assertEquals(2, statements.size(), statements.toString());
        assertEquals("SELECT 2", statements.get(1).text());
        assertFalse(statements.get(1).text().contains("DROP TABLE"));
    }

    /**
     * A dollar-quote-delimited statement's offsets start at its first non-trivia
     * token and end at its last, not at a leading or trailing comment.
     */
    @Test
    void trimsDollarQuoteDelimitedOffsetsToTheTokens() {
        String sql = "$$\n-- note\nSELECT 2 -- trailing\n$$";

        SqlStatement statement = SqlStatementSplitter.split(sql, true, "$$", false).getFirst();

        assertEquals(sql.indexOf("SELECT 2"), statement.startOffset());
        assertEquals(sql.indexOf("SELECT 2") + "SELECT 2".length(), statement.endOffset());
        assertFalse(statement.text().startsWith("--"));
        assertFalse(statement.text().endsWith("-- trailing"));
    }

    /**
     * A delimiter the splitter cannot represent is rejected instead of being
     * ignored silently.
     */
    @Test
    void rejectsAnUnsupportedDelimiter() {
        assertThrows(IllegalArgumentException.class,
                () -> SqlStatementSplitter.split("SELECT 1", true, "'x'", true));
        assertThrows(IllegalArgumentException.class,
                () -> SqlStatementSplitter.split("SELECT 1", true, "--", true));
    }

    /**
     * A null statement text is rejected.
     */
    @Test
    void rejectsNullStatementText() {
        assertThrows(NullPointerException.class, () -> new SqlStatement(null, 0, 0));
    }
}
