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
 * Verifies {@link RoutineBodies}: it extracts {@code $$} and {@code $tag$} bodies,
 * preserves absolute line/column positions, handles multiple routines, ignores
 * the declaration header, and falls back to a bare body.
 */
class RoutineBodiesTest {

    private static final Path FILE = Path.of("/db/function.sql");

    private static SqlUnit unit(String sql) {
        SqlSource source = new SqlSource(SqlSource.Kind.ROUTINE_BODY, FILE, null, false, ";", false, null);
        return new SqlUnit(source, FILE, sql, SqlLexer.tokenize(sql), SqlStatementSplitter.split(sql));
    }

    private static Token keyword(RoutineBodies.Body body, String keyword) {
        return body.tokens().stream()
                .filter(token -> !token.isTrivia() && token.matchesKeyword(keyword))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + keyword + " in " + body.name()));
    }

    @Test
    void extractsADollarQuotedBodyWithAbsolutePositions() {
        List<RoutineBodies.Body> bodies = RoutineBodies.find(List.of(unit("""
                CREATE FUNCTION app.f(i_x integer) RETURNS void AS $$
                BEGIN
                  EXECUTE 'x';
                END;
                $$ LANGUAGE plpgsql;
                """)));

        assertEquals(1, bodies.size());
        RoutineBodies.Body body = bodies.getFirst();
        assertEquals("app.f", body.name());
        assertEquals(RoutineBodies.Kind.FUNCTION, body.kind());
        Token execute = keyword(body, "EXECUTE");
        assertEquals(3, execute.line());
        assertEquals(3, execute.column());
    }

    @Test
    void extractsATaggedBodyAndKeepsAnInnerDollarString() {
        List<RoutineBodies.Body> bodies = RoutineBodies.find(List.of(unit("""
                CREATE FUNCTION app.f() RETURNS void AS $body$
                BEGIN
                  PERFORM $$inner$$;
                  EXECUTE 'x';
                END;
                $body$ LANGUAGE plpgsql;
                """)));

        assertEquals(1, bodies.size());
        RoutineBodies.Body body = bodies.getFirst();
        assertTrue(body.tokens().stream().anyMatch(token -> token.type()
                == io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType.DOLLAR_STRING
                && token.text().equals("$$inner$$")));
        Token execute = keyword(body, "EXECUTE");
        assertEquals(4, execute.line());
        assertEquals(3, execute.column());
    }

    @Test
    void keepsBodyTokensOutOfCommentsAndStrings() {
        RoutineBodies.Body body = RoutineBodies.find(List.of(unit("""
                CREATE FUNCTION f() RETURNS void AS $$
                BEGIN
                  -- EXECUTE is a comment
                  PERFORM 'EXECUTE is a string';
                  EXECUTE 'real';
                END;
                $$ LANGUAGE plpgsql;
                """))).getFirst();

        assertTrue(body.tokens().stream().anyMatch(token -> token.type().isTrivia()));
        assertEquals(1, body.tokens().stream()
                .filter(token -> !token.isTrivia() && token.matchesKeyword("EXECUTE"))
                .count());
        assertEquals(5, keyword(body, "EXECUTE").line());
    }

    @Test
    void extractsEveryRoutineAndTheProcedureKind() {
        List<RoutineBodies.Body> bodies = RoutineBodies.find(List.of(unit(
                "CREATE FUNCTION a() RETURNS int AS $$ SELECT 1; $$ LANGUAGE sql;"
                        + " CREATE PROCEDURE b() LANGUAGE plpgsql AS $$ BEGIN NULL; END; $$;")));

        assertEquals(2, bodies.size());
        assertEquals("a", bodies.get(0).name());
        assertEquals(RoutineBodies.Kind.FUNCTION, bodies.get(0).kind());
        assertEquals("b", bodies.get(1).name());
        assertEquals(RoutineBodies.Kind.PROCEDURE, bodies.get(1).kind());
    }

    @Test
    void preservesThePositionOfABodyOnTheDeclarationLine() {
        RoutineBodies.Body body = RoutineBodies.find(List.of(unit(
                "CREATE FUNCTION f() RETURNS void AS $$ BEGIN EXECUTE 'x'; END; $$ LANGUAGE plpgsql;"))).getFirst();

        Token execute = keyword(body, "EXECUTE");
        assertEquals(1, execute.line());
        assertEquals(46, execute.column());
    }

    @Test
    void fallsBackToABareBody() {
        List<RoutineBodies.Body> bodies = RoutineBodies.find(List.of(unit(
                "BEGIN SELECT 1 AS 'one'; EXECUTE format('DROP TABLE %I', 't'); END;")));

        assertEquals(1, bodies.size());
        assertEquals(RoutineBodies.Kind.UNKNOWN, bodies.getFirst().kind());
        assertEquals(null, bodies.getFirst().name());
        assertEquals(1, bodies.getFirst().tokens().stream()
                .filter(token -> !token.isTrivia() && token.matchesKeyword("EXECUTE"))
                .count());
    }

    @Test
    void extractsSingleQuotedBeginAtomicAndReturnBodies() {
        RoutineBodies.Body singleQuoted = RoutineBodies.find(List.of(unit(
                "CREATE FUNCTION app.f(i_x integer) RETURNS integer AS 'SELECT i_x' LANGUAGE sql;"))).getFirst();
        assertEquals("app.f", singleQuoted.name());
        assertEquals(RoutineBodies.Kind.FUNCTION, singleQuoted.kind());
        assertEquals(List.of("i_x"), singleQuoted.parameters().stream().map(RoutineBodies.Parameter::name).toList());
        assertTrue(singleQuoted.tokens().stream().anyMatch(token -> token.matchesKeyword("SELECT")));

        RoutineBodies.Body atomic = RoutineBodies.find(List.of(unit(
                "CREATE FUNCTION app.g(i_x int) RETURNS int LANGUAGE sql"
                        + " BEGIN ATOMIC SELECT i_x; SELECT i_x + 1; END;"))).getFirst();
        assertEquals(RoutineBodies.Kind.FUNCTION, atomic.kind());
        assertEquals(List.of("i_x"), atomic.parameters().stream().map(RoutineBodies.Parameter::name).toList());
        assertEquals(2, atomic.tokens().stream().filter(token -> token.matchesKeyword("SELECT")).count());
        assertTrue(atomic.tokens().stream().anyMatch(token -> token.matchesKeyword("END")));

        RoutineBodies.Body returned = RoutineBodies.find(List.of(unit(
                "CREATE FUNCTION app.h(i_x int) RETURNS int LANGUAGE sql RETURN i_x + 1;"))).getFirst();
        assertEquals(RoutineBodies.Kind.FUNCTION, returned.kind());
        assertEquals(List.of("i_x"), returned.parameters().stream().map(RoutineBodies.Parameter::name).toList());
        assertTrue(returned.tokens().stream().anyMatch(token -> token.matchesKeyword("RETURN")));

        List<RoutineBodies.Body> missingBody = RoutineBodies.find(List.of(unit(
                "CREATE FUNCTION f() RETURNS int LANGUAGE sql;")));
        assertEquals(1, missingBody.size());
        assertEquals(RoutineBodies.Kind.UNKNOWN, missingBody.getFirst().kind());
    }

    @Test
    void parsesReturnsTableColumnsAsOutParameters() {
        RoutineBodies.Body body = RoutineBodies.find(List.of(unit(
                "CREATE FUNCTION app.f(i_x integer) RETURNS TABLE (x integer, y text)"
                        + " AS $$ SELECT 1, 'a' $$ LANGUAGE sql;"))).getFirst();

        assertEquals(List.of("i_x", "x", "y"),
                body.parameters().stream().map(RoutineBodies.Parameter::name).toList());
        assertEquals(List.of(RoutineBodies.ParameterMode.IN, RoutineBodies.ParameterMode.OUT,
                        RoutineBodies.ParameterMode.OUT),
                body.parameters().stream().map(RoutineBodies.Parameter::mode).toList());
    }

    /**
     * Body searches stay within the declaration's statement, and the earliest
     * body form wins rather than a later statement's AS body.
     */
    @Test
    void boundsBodySearchToTheDeclarationAndPicksTheEarliestForm() {
        String sql = "CREATE FUNCTION a() RETURNS int LANGUAGE sql"
                + " BEGIN ATOMIC SELECT 1 AS 'alias'; END;"
                + " CREATE FUNCTION b() RETURNS int AS $$ SELECT 2 $$ LANGUAGE sql;";
        List<RoutineBodies.Body> bodies = RoutineBodies.find(List.of(unit(sql)));

        assertEquals(2, bodies.size());
        assertEquals("a", bodies.getFirst().name());
        assertTrue(bodies.get(0).tokens().stream().anyMatch(token -> token.matchesKeyword("BEGIN")));
        assertTrue(bodies.get(0).tokens().stream().noneMatch(token -> token.matchesKeyword("SELECT")
                && token.text().equals("2")));
        assertEquals("b", bodies.get(1).name());
        assertTrue(bodies.get(1).tokens().stream().anyMatch(token -> token.text().equals("2")));
    }

    /**
     * A RETURN body stops at the implicit GO delimiter's statement boundary.
     */
    @Test
    void returnBodyStopsBeforeTheNextImplicitDelimiterStatement() {
        RoutineBodies.Body body = RoutineBodies.find(List.of(unit(
                "CREATE FUNCTION f() RETURNS int LANGUAGE sql RETURN 1\nGO\nSELECT 2;"))).getFirst();

        assertTrue(body.tokens().stream().anyMatch(token -> token.matchesKeyword("RETURN")));
        assertTrue(body.tokens().stream().noneMatch(token -> token.matchesKeyword("SELECT")));
    }

    /**
     * A CASE expression inside BEGIN ATOMIC ends at its own END, leaving the
     * following statement and routine declaration intact.
     */
    @Test
    void caseEndInsideBeginAtomicDoesNotCloseTheBody() {
        String sql = "CREATE FUNCTION a() RETURNS int LANGUAGE sql BEGIN ATOMIC"
                + " SELECT CASE WHEN true THEN 1 ELSE 2 END; SELECT 3; END;"
                + " CREATE FUNCTION b() RETURNS int AS $$ SELECT 4 $$ LANGUAGE sql;";
        List<RoutineBodies.Body> bodies = RoutineBodies.find(List.of(unit(sql)));

        assertEquals(2, bodies.size());
        assertEquals("a", bodies.get(0).name());
        assertEquals(2, bodies.get(0).tokens().stream()
                .filter(token -> token.matchesKeyword("SELECT")).count());
        assertEquals("b", bodies.get(1).name());
    }

    /**
     * A doubled quote in a single-quoted body keeps later token positions aligned
     * with the original source, and an E-string body decodes backslash escapes
     * without producing lexer errors.
     */
    @Test
    void mapsQuotedAndEscapedLiteralBodyPositionsToTheSource() {
        String singleSql = "CREATE FUNCTION f() RETURNS void AS"
                + " 'BEGIN PERFORM ''x''; END;' LANGUAGE plpgsql;";
        RoutineBodies.Body single = RoutineBodies.find(List.of(unit(singleSql))).getFirst();
        Token perform = keyword(single, "PERFORM");
        int sourceOffset = singleSql.indexOf("PERFORM");
        assertEquals(sourceOffset + 1, perform.column());
        assertTrue(single.tokens().stream().noneMatch(token -> token.type()
                == io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType.ERROR));
        Token string = single.tokens().stream()
                .filter(token -> token.type() == io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType.STRING)
                .findFirst().orElseThrow();
        assertEquals("''x''", string.text());
        assertEquals(string.startOffset() + string.text().length(), string.endOffset());

        String escapedSql = "CREATE FUNCTION g() RETURNS void AS"
                + " E'BEGIN\\n  EXECUTE \\'x\\';\\nEND;' LANGUAGE plpgsql;";
        RoutineBodies.Body escaped = RoutineBodies.find(List.of(unit(escapedSql))).getFirst();
        assertTrue(escaped.tokens().stream().anyMatch(token -> token.matchesKeyword("EXECUTE")));
        assertTrue(escaped.tokens().stream().noneMatch(token -> token.type()
                == io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType.ERROR));
    }

    @Test
    void doesNotExtractTheDeclarationHeader() {
        RoutineBodies.Body body = RoutineBodies.find(List.of(unit(
                "CREATE FUNCTION execute() RETURNS int AS $$ BEGIN RETURN 1; END; $$ LANGUAGE plpgsql;"))).getFirst();

        assertEquals("execute", body.name());
        assertTrue(body.tokens().stream()
                .noneMatch(token -> !token.isTrivia() && token.matchesKeyword("EXECUTE")));
    }

    @Test
    void parsesNamedParametersAndTheirModes() {
        RoutineBodies.Body body = RoutineBodies.find(List.of(unit(
                        "CREATE FUNCTION app.f(i_x integer, OUT o_y text, INOUT io_z bigint,"
                                + " IN OUT io_w text, VARIADIC i_values integer[]) RETURNS void"
                                + " AS $$ BEGIN NULL; END; $$ LANGUAGE plpgsql;")))
                .getFirst();

        assertEquals(List.of("i_x", "o_y", "io_z", "io_w", "i_values"),
                body.parameters().stream().map(RoutineBodies.Parameter::name).toList());
        assertEquals(List.of(RoutineBodies.ParameterMode.IN, RoutineBodies.ParameterMode.OUT,
                        RoutineBodies.ParameterMode.INOUT, RoutineBodies.ParameterMode.INOUT,
                        RoutineBodies.ParameterMode.VARIADIC),
                body.parameters().stream().map(RoutineBodies.Parameter::mode).toList());
    }

    @Test
    void skipsUnnamedParametersWithDefaults() {
        RoutineBodies.Body body = RoutineBodies.find(List.of(unit(
                        "CREATE FUNCTION app.f(integer DEFAULT 5, integer = 6, i_real text DEFAULT 'x')"
                                + " RETURNS void AS $$ BEGIN NULL; END; $$ LANGUAGE plpgsql;")))
                .getFirst();

        assertEquals(List.of("i_real"),
                body.parameters().stream().map(RoutineBodies.Parameter::name).toList());
    }

    @Test
    void skipsUnnamedParametersAndMultiWordTypes() {
        RoutineBodies.Body body = RoutineBodies.find(List.of(unit(
                        "CREATE FUNCTION app.f(integer, double precision, character varying, numeric(10, 2),"
                                + " app.custom_type, i_real text) RETURNS void AS $$ BEGIN NULL; END; $$ LANGUAGE plpgsql;")))
                .getFirst();

        assertEquals(List.of("i_real"),
                body.parameters().stream().map(RoutineBodies.Parameter::name).toList());
    }

    @Test
    void skipsIntervalAndNationalCharacterTypes() {
        RoutineBodies.Body body = RoutineBodies.find(List.of(unit(
                        "CREATE FUNCTION app.f(interval hour to minute, national character varying, i_real text)"
                                + " RETURNS void AS $$ BEGIN NULL; END; $$ LANGUAGE plpgsql;")))
                .getFirst();

        assertEquals(List.of("i_real"),
                body.parameters().stream().map(RoutineBodies.Parameter::name).toList());
    }

    @Test
    void foldsUnquotedNamesAndKeepsQuotedNames() {
        RoutineBodies.Body unquoted = RoutineBodies.find(List.of(unit(
                        "CREATE FUNCTION App.Foo(I_X integer) RETURNS void AS $$ BEGIN NULL; END;"
                                + " $$ LANGUAGE plpgsql;")))
                .getFirst();
        assertEquals("app.foo", unquoted.name());
        assertEquals("i_x", unquoted.parameters().getFirst().name());

        RoutineBodies.Body quoted = RoutineBodies.find(List.of(unit(
                        "CREATE FUNCTION \"App\".\"Foo\"(\"I_X\" integer) RETURNS void AS $$ BEGIN NULL; END;"
                                + " $$ LANGUAGE plpgsql;")))
                .getFirst();
        assertEquals("App.Foo", quoted.name());
        assertEquals("I_X", quoted.parameters().getFirst().name());
    }

    @Test
    void capturesTheParameterNameTokenPosition() {
        RoutineBodies.Parameter parameter = RoutineBodies.find(List.of(unit("""
                CREATE FUNCTION app.f(
                    i_x integer
                ) RETURNS void AS $$ BEGIN NULL; END; $$ LANGUAGE plpgsql;
                """))).getFirst().parameters().getFirst();

        assertEquals("i_x", parameter.name());
        assertEquals(2, parameter.token().line());
        assertEquals(5, parameter.token().column());
    }
}
