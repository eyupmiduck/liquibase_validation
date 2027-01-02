package io.github.eyupmiduck.changelogvalidator.testing;

import io.github.eyupmiduck.changelogvalidator.linter.report.Json;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link CatalogSnapshot#compare} ignores formatting-only differences
 * in captured SQL definition fields while still reporting semantic, literal,
 * token-boundary, comment and malformed-definition differences.
 */
class CatalogSnapshotNormalizationTest {

    private static String lines(String sql) {
        return Arrays.stream(sql.split("\n", -1))
                .map(Json::quote)
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String functionDocument(String language, String definition) {
        return "{\"language\":" + Json.quote(language) + ",\"definition\":" + lines(definition) + "}";
    }

    private static String linesFieldDocument(String field, String sql) {
        return "{\"" + field + "\":" + lines(sql) + "}";
    }

    private static String fieldDocument(String field, String sql) {
        return "{\"" + field + "\":" + Json.quote(sql) + "}";
    }

    private static CatalogSnapshot.Report compare(String key, String expected, String actual) {
        return CatalogSnapshot.compare(Map.of(key, expected), Map.of(key, actual));
    }

    private static void assertEquivalent(String key, String expected, String actual) {
        CatalogSnapshot.Report report = compare(key, expected, actual);
        assertTrue(report.equivalent(), () -> report.describe(20));
    }

    private static void assertChanged(String key, String expected, String actual) {
        CatalogSnapshot.Report report = compare(key, expected, actual);
        assertEquals(Set.of(key), report.changed().keySet(), () -> report.describe(20));
        assertEquals(expected, report.changed().get(key).expected());
        assertEquals(actual, report.changed().get(key).actual());
    }

    /**
     * Ignores spacing, indentation, tabs and line breaks in a PL/pgSQL dollar
     * body while preserving the surrounding function definition.
     */
    @Test
    void ignoresPlpgsqlBodyWhitespace() {
        String key = "function/fixture.f(integer)";
        String expected = functionDocument("plpgsql", """
                CREATE OR REPLACE FUNCTION fixture.f(i integer)
                 RETURNS integer
                 LANGUAGE plpgsql
                AS $function$
                DECLARE
                    l_value integer := i;
                BEGIN
                    RETURN l_value + 1;
                END
                $function$
                """);
        String actual = functionDocument("plpgsql", """
                CREATE OR REPLACE FUNCTION fixture.f(i integer)
                RETURNS integer
                LANGUAGE plpgsql
                AS $function$
                DECLARE
                \tl_value   integer   :=   i;
                BEGIN
                RETURN l_value
                    + 1;
                END
                $function$
                """);

        assertEquivalent(key, expected, actual);
    }

    /**
     * Re-lexes a single-quoted SQL {@code AS} body, so its inner formatting is
     * ignored as well.
     */
    @Test
    void ignoresSqlSingleQuotedBodyWhitespace() {
        String key = "function/fixture.f(integer)";
        String expected = functionDocument("sql",
                "CREATE OR REPLACE FUNCTION fixture.f(i integer)\n"
                        + " RETURNS integer\n LANGUAGE sql\nAS 'SELECT i + 1'");
        String actual = functionDocument("sql",
                "CREATE OR REPLACE FUNCTION fixture.f(i integer)\n"
                        + "RETURNS integer\nLANGUAGE sql\nAS 'SELECT  i\n    +  1'");

        assertEquivalent(key, expected, actual);
    }

    /**
     * Ignores formatting inside a SQL-standard {@code BEGIN ATOMIC} body, which
     * pg_get_functiondef deparses directly rather than as a string literal.
     */
    @Test
    void ignoresSqlStandardBodyWhitespace() {
        String key = "function/fixture.f(integer)";
        String expected = functionDocument("sql", """
                CREATE OR REPLACE FUNCTION fixture.f(i integer)
                 RETURNS integer
                 LANGUAGE sql
                BEGIN ATOMIC
                 SELECT (i + 1);
                END
                """);
        String actual = functionDocument("sql", """
                CREATE OR REPLACE FUNCTION fixture.f(i integer)
                RETURNS integer
                LANGUAGE sql
                BEGIN ATOMIC
                SELECT
                    ( i+1 );
                END
                """);

        assertEquivalent(key, expected, actual);
    }

    /**
     * Ignores formatting in a SQL {@code RETURN} body, which pg_get_functiondef
     * also emits as tokens rather than a string literal.
     */
    @Test
    void ignoresSqlReturnBodyWhitespace() {
        String key = "function/fixture.f(integer)";
        String expected = functionDocument("sql",
                "CREATE OR REPLACE FUNCTION fixture.f(i integer)\n RETURNS integer\n LANGUAGE sql\nRETURN i + 1");
        String actual = functionDocument("sql",
                "CREATE OR REPLACE FUNCTION fixture.f(i integer)\nRETURNS integer\nLANGUAGE sql\nRETURN   i\n +\n 1");

        assertEquivalent(key, expected, actual);
    }

    /**
     * Ignores whitespace around a PL/pgSQL range separator, whose dots must not
     * be fused with adjacent numeric literals during lexing.
     */
    @Test
    void ignoresPlpgsqlRangeOperatorWhitespace() {
        String key = "function/fixture.loop()";
        String expected = functionDocument("plpgsql", """
                CREATE OR REPLACE FUNCTION fixture.loop() RETURNS void
                LANGUAGE plpgsql
                AS $function$
                BEGIN
                    FOR i IN 1..10 LOOP
                        NULL;
                    END LOOP;
                END
                $function$
                """);
        String actual = functionDocument("plpgsql", """
                CREATE OR REPLACE FUNCTION fixture.loop() RETURNS void
                LANGUAGE plpgsql
                AS $function$
                BEGIN
                    FOR i IN 1 .. 10 LOOP
                        NULL;
                    END LOOP;
                END
                $function$
                """);

        assertEquivalent(key, expected, actual);
    }

    /**
     * Ignores whitespace around a valid PostgreSQL backtick operator while
     * keeping the operator text significant.
     */
    @Test
    void ignoresWhitespaceAroundBacktickOperator() {
        String key = "function/fixture.backtick()";
        String expected = functionDocument("sql",
                "CREATE FUNCTION fixture.backtick() RETURNS integer LANGUAGE sql "
                        + "AS $function$SELECT 1`2$function$");
        String actual = functionDocument("sql",
                "CREATE FUNCTION fixture.backtick() RETURNS integer LANGUAGE sql "
                        + "AS $function$SELECT  1 ` 2$function$");

        assertEquivalent(key, expected, actual);
    }

    /**
     * Ignores whitespace changes inside comments while keeping comment kind and
     * non-whitespace content significant.
     */
    @Test
    void ignoresCommentWhitespaceButKeepsContent() {
        String key = "relation/fixture.v";
        String expected = linesFieldDocument("view_definition",
                " SELECT 1 /* a b */ -- line comment\n");
        String actual = linesFieldDocument("view_definition",
                "SELECT 1 /*ab*/ --line comment\n");

        assertEquivalent(key, expected, actual);

        assertChanged(key,
                linesFieldDocument("view_definition", "SELECT 1 -- a\n"),
                linesFieldDocument("view_definition", "SELECT 1 -- b\n"));
        assertChanged(key,
                linesFieldDocument("view_definition", "SELECT 1 -- a\n"),
                linesFieldDocument("view_definition", "SELECT 1 /* a */\n"));
    }

    /**
     * Normalises every supported SQL definition field: view definition and
     * partition clauses, column default, constraint, index, domain default and
     * constraint, trigger and policy expressions.
     */
    @Test
    void ignoresFormattingInEverySqlDefinitionField() {
        String relation = "relation/fixture.t";
        assertEquivalent(relation,
                linesFieldDocument("view_definition", " SELECT id + 1\n FROM fixture.t\n"),
                linesFieldDocument("view_definition", "SELECT id\n +\n 1 FROM fixture.t\n"));
        assertEquivalent(relation,
                fieldDocument("partition_key", "RANGE (k1, k2)"),
                fieldDocument("partition_key", "RANGE(k1 ,\n k2)"));
        assertEquivalent(relation,
                fieldDocument("partition_bound", "FOR VALUES FROM ('a', 1) TO (MAXVALUE)"),
                fieldDocument("partition_bound", "FOR VALUES FROM('a',1) TO ( MAXVALUE )"));
        assertEquivalent("column/fixture.t.id",
                fieldDocument("default", "nextval('fixture.seq'::regclass)"),
                fieldDocument("default", "nextval ( 'fixture.seq' :: regclass )"));
        assertEquivalent("constraint/fixture.t.check",
                fieldDocument("definition", "CHECK ((amount > 0))"),
                fieldDocument("definition", "CHECK ( ( amount\n > 0 ) )"));
        assertEquivalent("index/fixture.t_idx",
                fieldDocument("definition", "CREATE INDEX t_idx ON fixture.t USING btree (name)"),
                fieldDocument("definition", "CREATE INDEX t_idx\n ON fixture.t USING btree\n ( name )"));
        assertEquivalent("trigger/fixture.t.trg",
                fieldDocument("definition",
                        "CREATE TRIGGER trg BEFORE UPDATE ON fixture.t FOR EACH ROW EXECUTE FUNCTION fixture.f()"),
                fieldDocument("definition",
                        "CREATE TRIGGER trg\n BEFORE UPDATE ON fixture.t\n FOR EACH ROW EXECUTE FUNCTION fixture.f ( )"));
        assertEquivalent("policy/fixture.t.pol",
                fieldDocument("using", "id > 0 AND name <> ''"),
                fieldDocument("using", "id>0\nAND name<>''"));
        assertEquivalent("policy/fixture.t.pol",
                fieldDocument("check", "id > 0"),
                fieldDocument("check", "id  >  0"));
        assertEquivalent("domain/fixture.positive",
                "{\"default\":\"1\",\"constraints\":[{\"name\":\"positive_check\","
                        + "\"definition\":\"CHECK ((VALUE > 0))\"}]}",
                "{\"default\":\" 1 \",\"constraints\":[{\"name\":\"positive_check\","
                        + "\"definition\":\"CHECK ((VALUE>0))\"}]}");
    }

    /**
     * Normalises the outer routine statement for a non-SQL language while
     * preserving its body literal exactly.
     */
    @Test
    void normalisesNonSqlRoutineOuterWhitespaceOnly() {
        String key = "function/fixture.python(integer)";
        String expected = functionDocument("plpython3u", """
                CREATE OR REPLACE FUNCTION fixture.python(i integer)
                 RETURNS integer
                 LANGUAGE plpython3u
                AS $function$
                def f(i):
                    return i + 1
                $function$
                """);
        String actual = functionDocument("plpython3u", """
                CREATE OR REPLACE FUNCTION fixture.python(i integer)
                RETURNS integer
                LANGUAGE plpython3u
                AS $function$
                def f(i):
                    return i + 1
                $function$
                """);

        assertEquivalent(key, expected, actual);

        assertChanged(key, expected, functionDocument("plpython3u", """
                CREATE OR REPLACE FUNCTION fixture.python(i integer)
                RETURNS integer
                LANGUAGE plpython3u
                AS $function$
                def f(i):
                    return i+1
                $function$
                """));
        assertChanged(key, expected, functionDocument("plpython3u", """
                CREATE OR REPLACE FUNCTION fixture.python(i integer)
                RETURNS integer
                LANGUAGE plpython3u
                AS $function$
                def f(i):
                  return i + 1
                $function$
                """));
    }

    /**
     * Reports a semantic token change in a routine body and keeps the raw
     * documents in the change report.
     */
    @Test
    void reportsSemanticRoutineChange() {
        String key = "function/fixture.f(integer)";
        String expected = functionDocument("plpgsql", """
                CREATE OR REPLACE FUNCTION fixture.f(i integer) RETURNS integer LANGUAGE plpgsql AS $function$
                BEGIN
                    RETURN i + 1;
                END
                $function$
                """);
        String actual = functionDocument("plpgsql", """
                CREATE OR REPLACE FUNCTION fixture.f(i integer) RETURNS integer LANGUAGE plpgsql AS $function$
                BEGIN
                    RETURN i + 2;
                END
                $function$
                """);

        assertChanged(key, expected, actual);
    }

    /**
     * Reports whitespace inside string literals and quoted identifiers, including
     * a nested dollar-quoted literal.
     */
    @Test
    void reportsLiteralWhitespaceChanges() {
        String functionKey = "function/fixture.f()";
        assertChanged(functionKey,
                functionDocument("sql", "CREATE FUNCTION fixture.f() RETURNS text LANGUAGE sql AS $function$SELECT 'a b'$function$"),
                functionDocument("sql", "CREATE FUNCTION fixture.f() RETURNS text LANGUAGE sql AS $function$SELECT 'ab'$function$"));
        assertChanged(functionKey,
                functionDocument("sql", "CREATE FUNCTION fixture.f() RETURNS text LANGUAGE sql AS $function$SELECT \"a b\"$function$"),
                functionDocument("sql", "CREATE FUNCTION fixture.f() RETURNS text LANGUAGE sql AS $function$SELECT \"ab\"$function$"));
        assertChanged(functionKey,
                functionDocument("plpgsql", """
                        CREATE FUNCTION fixture.f() RETURNS text LANGUAGE plpgsql AS $function$
                        BEGIN
                            RETURN $q$SELECT 1$q$;
                        END
                        $function$
                        """),
                functionDocument("plpgsql", """
                        CREATE FUNCTION fixture.f() RETURNS text LANGUAGE plpgsql AS $function$
                        BEGIN
                            RETURN $q$SELECT  1$q$;
                        END
                        $function$
                        """));
        assertChanged("column/fixture.t.text_default",
                fieldDocument("default", "'a b'::text"),
                fieldDocument("default", "'ab'::text"));
    }

    /**
     * Does not conflate whitespace removal with token boundaries such as
     * {@code - -} versus {@code --}, {@code / *} versus {@code /*}, adjacent
     * words or adjacent numbers.
     */
    @Test
    void doesNotConflateTokenBoundaries() {
        String key = "column/fixture.t.expr";
        assertChanged(key,
                fieldDocument("default", "SELECT - -1"),
                fieldDocument("default", "SELECT -- 1"));
        assertChanged(key,
                fieldDocument("default", "SELECT 1 / * 2"),
                fieldDocument("default", "SELECT 1 /* 2 */"));
        assertChanged(key,
                fieldDocument("default", "SELECT a b"),
                fieldDocument("default", "SELECT ab"));
        assertChanged(key,
                fieldDocument("default", "SELECT 1 2"),
                fieldDocument("default", "SELECT 12"));
    }

    /**
     * Keeps non-SQL fields, including comments and names, exact.
     */
    @Test
    void keepsNonSqlFieldsExact() {
        String key = "function/fixture.f(integer)";
        String base = "{\"language\":\"sql\",\"definition\":[\"SELECT 1\"],\"comment\":";
        assertChanged(key,
                base + "\"fixture comment\"}",
                base + "\"fixture  comment\"}");
    }

    /**
     * Fails closed on SQL lexer errors and malformed JSON: differing raw text is
     * reported changed instead of being folded into a false equivalence.
     */
    @Test
    void failsClosedOnMalformedInput() {
        String key = "column/fixture.t.broken";
        assertChanged(key,
                fieldDocument("default", "SELECT 'unterminated"),
                fieldDocument("default", "SELECT   'unterminated"));
        assertChanged(key,
                fieldDocument("default", "SELECT 'ok'"),
                fieldDocument("default", "SELECT 'unterminated"));
        assertEquivalent(key,
                "{\"default\": 42}",
                "{\"default\": 42}");
        assertChanged(key,
                "{\"default\": 42}",
                "{\"default\": \" 42 \"}");
        assertChanged(key,
                "{\"default\": \"SELECT 1\"}",
                "{\"default\": ");
        assertChanged(key,
                "not json",
                "still not json");
    }

    /**
     * Fails closed when a definition field has an unexpected JSON shape.
     */
    @Test
    void failsClosedOnUnexpectedDefinitionShape() {
        String key = "function/fixture.f(integer)";
        assertChanged(key,
                "{\"language\":\"sql\",\"definition\":[\"SELECT 1\"]}",
                "{\"language\":\"sql\",\"definition\":[1]}");
        assertChanged(key,
                "{\"language\":\"sql\",\"definition\":[\"SELECT 1\", 2]}",
                "{\"language\":\"sql\",\"definition\":[\"SELECT 1\"]}");
    }

    /**
     * Fails closed when a line-array definition field is supplied as a string or
     * a string definition field as a line array.
     */
    @Test
    void failsClosedOnSwappedDefinitionShapes() {
        String functionKey = "function/fixture.f(integer)";
        assertChanged(functionKey,
                "{\"language\":\"sql\",\"definition\":[\"SELECT 1\"]}",
                "{\"language\":\"sql\",\"definition\":\"SELECT 1\"}");

        String relationKey = "relation/fixture.v";
        assertChanged(relationKey,
                linesFieldDocument("view_definition", " SELECT 1\n"),
                fieldDocument("view_definition", " SELECT 1\n"));

        String columnKey = "column/fixture.t.c";
        assertChanged(columnKey,
                fieldDocument("default", "1 + 2"),
                linesFieldDocument("default", "1 + 2"));
    }
}
