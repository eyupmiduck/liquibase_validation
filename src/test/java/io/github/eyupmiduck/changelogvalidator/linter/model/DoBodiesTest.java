package io.github.eyupmiduck.changelogvalidator.linter.model;

import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatementSplitter;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link DoBodies}: anonymous {@code DO} blocks with tagged or
 * untagged dollar quotes are re-lexed at absolute positions, while ordinary
 * SQL is ignored.
 */
class DoBodiesTest {

    private static final Path FILE = Path.of("/db/changes.sql");

    private static SqlUnit unit(String sql) {
        SqlSource source = new SqlSource(SqlSource.Kind.INLINE_SQL, null, sql, true, ";", true, null);
        return new SqlUnit(source, FILE, sql, SqlLexer.tokenize(sql), SqlStatementSplitter.split(sql));
    }

    /**
     * An untagged DO body is re-lexed with absolute line and column positions.
     */
    @Test
    void extractsAnUntaggedDoBodyWithAbsolutePositions() {
        List<DoBodies.Body> bodies = DoBodies.find(List.of(unit(
                "DO $$\nBEGIN\n  ALTER TABLE t ADD COLUMN c int;\nEND;\n$$;")));

        assertEquals(1, bodies.size());
        Token alter = bodies.getFirst().tokens().stream()
                .filter(token -> !token.isTrivia() && token.matchesKeyword("ALTER"))
                .findFirst().orElseThrow();
        assertEquals(3, alter.line());
        assertEquals(3, alter.column());
    }

    /**
     * A LANGUAGE clause before the body and a tagged dollar quote are supported.
     */
    @Test
    void extractsALanguagePrefixedTaggedBody() {
        List<DoBodies.Body> bodies = DoBodies.find(List.of(unit(
                "DO LANGUAGE plpgsql $body$ BEGIN DROP TABLE t; END; $body$;")));

        assertEquals(1, bodies.size());
        assertTrue(bodies.getFirst().tokens().stream()
                .anyMatch(token -> token.matchesKeyword("DROP")));
    }

    /**
     * An unsplit command can contain several DO blocks; every block is extracted
     * rather than only the first.
     */
    @Test
    void extractsEveryDoBlockInAnUnsplitCommand() {
        String sql = "DO $$ BEGIN DROP TABLE t1; END $$; DO $$ BEGIN DROP TABLE t2; END $$;";
        SqlSource source = new SqlSource(SqlSource.Kind.INLINE_SQL, null, sql, true, "", true, null);
        SqlUnit unsplit = new SqlUnit(source, FILE, sql, SqlLexer.tokenize(sql),
                SqlStatementSplitter.split(sql, true, "", true));

        List<DoBodies.Body> bodies = DoBodies.find(List.of(unsplit));

        assertEquals(2, bodies.size());
        assertTrue(bodies.get(0).tokens().stream().anyMatch(token -> token.text().equals("t1")));
        assertTrue(bodies.get(1).tokens().stream().anyMatch(token -> token.text().equals("t2")));
    }

    /**
     * A string language name and single-quoted or E-string code bodies are valid
     * PostgreSQL DO forms and are extracted with their escapes decoded.
     */
    @Test
    void extractsStringLanguageAndLiteralCodeBodies() {
        List<DoBodies.Body> language = DoBodies.find(List.of(unit(
                "DO LANGUAGE 'plpgsql' $body$ BEGIN DROP TABLE t; END; $body$;")));
        assertEquals(1, language.size());
        assertTrue(language.getFirst().tokens().stream().anyMatch(token -> token.matchesKeyword("DROP")));

        List<DoBodies.Body> single = DoBodies.find(List.of(unit(
                "DO 'BEGIN PERFORM ''x''; DROP TABLE t; END';")));
        assertEquals(1, single.size());
        assertTrue(single.getFirst().tokens().stream().anyMatch(token -> token.matchesKeyword("DROP")));
        assertTrue(single.getFirst().tokens().stream().noneMatch(token -> token.type()
                == io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType.ERROR));

        List<DoBodies.Body> escaped = DoBodies.find(List.of(unit(
                "DO E'BEGIN\\n  DROP TABLE t;\\nEND';")));
        assertEquals(1, escaped.size());
        assertTrue(escaped.getFirst().tokens().stream().anyMatch(token -> token.matchesKeyword("DROP")));
        assertTrue(escaped.getFirst().tokens().stream().noneMatch(token -> token.type()
                == io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType.ERROR));
    }

    /**
     * Ordinary SQL and DO nested inside a routine body are not top-level DO
     * blocks.
     */
    @Test
    void ignoresNonDoStatementsAndRoutineBodies() {
        assertTrue(DoBodies.find(List.of(unit("SELECT do FROM t;"))).isEmpty());
        assertTrue(DoBodies.find(List.of(unit(
                        "CREATE FUNCTION f() RETURNS void AS $$ BEGIN DO $$ BEGIN NULL; END $$; END; $$ LANGUAGE plpgsql;")))
                .isEmpty());
    }
}
