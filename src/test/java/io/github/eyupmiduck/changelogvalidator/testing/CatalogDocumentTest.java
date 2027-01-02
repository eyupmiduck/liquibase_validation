package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the dependency-free JSON reader used by {@link CatalogDocument} for
 * comparing captured catalog documents.
 */
class CatalogDocumentTest {

    /**
     * Parses the JSON value types, nested containers and every string escape.
     */
    @Test
    void parsesValuesAndStringEscapes() {
        assertEquals(CatalogDocument.parse("\"A\""), CatalogDocument.parse("\"\\u0041\""));
        assertEquals(CatalogDocument.parse("\"/\""), CatalogDocument.parse("\"\\/\""));
        assertEquals(CatalogDocument.parse("\"\\b\\f\\n\\r\\t\\\"\\\\\""),
                CatalogDocument.parse("\"\\u0008\\u000c\\u000a\\u000d\\u0009\\u0022\\u005c\""));
        assertEquals(CatalogDocument.parse("{\"a\":[1,2],\"b\":{}}"),
                CatalogDocument.parse(" { \"b\" : { } , \"a\" : [ 1 , 2 ] } "));
        assertEquals(CatalogDocument.parse("{\"empty\":[],\"null\":null}"),
                CatalogDocument.parse("{\"null\":null,\"empty\":[]}"));
        assertEquals(CatalogDocument.parse("true"), CatalogDocument.parse(" true "));
        assertEquals(CatalogDocument.parse("null"), CatalogDocument.parse(" null "));
        assertEquals(CatalogDocument.parse("1.25e-3"), CatalogDocument.parse(" 1.25e-3 "));
        assertEquals(CatalogDocument.parse("1E+3"), CatalogDocument.parse(" 1E+3 "));
        assertNotEquals(CatalogDocument.parse("1.0"), CatalogDocument.parse("1.00"));
    }

    /**
     * Keeps JSON value kinds distinct, so a number, string, boolean and null do
     * not compare equal to one another.
     */
    @Test
    void keepsJsonValueKindsDistinct() {
        assertNotEquals(CatalogDocument.parse("1"), CatalogDocument.parse("\"1\""));
        assertNotEquals(CatalogDocument.parse("true"), CatalogDocument.parse("\"true\""));
        assertNotEquals(CatalogDocument.parse("true"), CatalogDocument.parse("false"));
        assertNotEquals(CatalogDocument.parse("null"), CatalogDocument.parse("\"null\""));
        assertNotEquals(CatalogDocument.parse("{\"a\":1}"), CatalogDocument.parse("{\"a\":2}"));
    }

    /**
     * Rejects malformed JSON instead of silently producing a partial value tree.
     *
     * @param json the malformed document
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "{",
            "}",
            "{\"a\"}",
            "{\"a\":}",
            "{\"a\":1,}",
            "{\"a\":1,\"a\":2}",
            "{\"a\":1 \"b\":2}",
            "{\"a\":01}",
            "{\"a\":[}",
            "{\"a\":[1 2]}",
            "[",
            "[1,]",
            "[1}",
            "[] x",
            "\"unterminated",
            "\"bad\\q\"",
            "\"bad\\u12G4\"",
            "\"bad\\u12\"",
            "\"line\nbreak\"",
            "\"trailing\\",
            "tru",
            "false x",
            "nullx",
            "@",
            "-",
            "-x",
            "1.",
            "1e",
            "1e+",
            "1e-x",
            "1x"
    })
    void rejectsMalformedJson(String json) {
        assertThrows(IllegalArgumentException.class, () -> CatalogDocument.parse(json));
    }

    /**
     * Rejects a null JSON input with a null-pointer error rather than trying to
     * parse it.
     */
    @Test
    void rejectsNullInput() {
        assertThrows(NullPointerException.class, () -> CatalogDocument.parse(null));
    }

    /**
     * Rejects a unicode escape whose four hex digits include non-ASCII
     * characters, even though {@link Character#digit} would accept them.
     */
    @Test
    void rejectsNonAsciiHexDigitsInUnicodeEscape() {
        String json = "\"\\u" + '\uFF10' + '\uFF10' + '\uFF14' + '\uFF11' + "\"";

        assertThrows(IllegalArgumentException.class, () -> CatalogDocument.parse(json));
    }

    /**
     * Rejects nesting beyond the parser's bounded depth instead of recursing
     * without limit.
     */
    @Test
    void rejectsExcessivelyDeepNesting() {
        assertDoesNotThrow(() -> CatalogDocument.parse("[".repeat(64) + "]".repeat(64)));
        assertThrows(IllegalArgumentException.class,
                () -> CatalogDocument.parse("[".repeat(65) + "]".repeat(65)));
    }
}
