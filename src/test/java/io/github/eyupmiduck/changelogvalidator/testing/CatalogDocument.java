package io.github.eyupmiduck.changelogvalidator.testing;

import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlStringLiterals;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;

import java.util.*;
import java.util.function.UnaryOperator;

/**
 * Compares captured catalog JSON documents semantically.
 *
 * <p>Only formatting-only SQL whitespace differences in the listed SQL
 * definition fields are ignored. The documents themselves stay raw: capture,
 * dump and {@link CatalogSnapshot.Change} keep the exact text returned by
 * PostgreSQL, and normalisation happens while {@link CatalogSnapshot#compare}
 * compares two differing documents.
 *
 * <p>SQL is compared as a {@link SqlLexer} token sequence with whitespace
 * removed, so token boundaries, string literals and quoted identifiers stay
 * significant. Comment whitespace is removed while the comment kind and
 * non-whitespace content stay significant. For {@code sql} and {@code plpgsql}
 * routine definitions the {@code AS} body literal is re-lexed with
 * {@link SqlStringLiterals}; other languages, including their body literals,
 * are only normalised at the outer statement level. Malformed JSON or SQL
 * (including lexer errors) fails closed and leaves the raw text compared
 * verbatim.
 */
final class CatalogDocument {

    private CatalogDocument() {
    }

    /**
     * Compares two JSON documents from the same catalog object key.
     *
     * @param key      the {@code kind/qualified-name} catalog key
     * @param expected the from-scratch document
     * @param actual   the upgraded document
     * @return {@code true} when the documents are equivalent
     */
    static boolean equivalent(String key, String expected, String actual) {
        if (Objects.equals(expected, actual)) {
            return true;
        }
        if (expected == null || actual == null) {
            return false;
        }
        Value expectedValue;
        Value actualValue;
        try {
            expectedValue = normalize(key, parseValue(expected));
            actualValue = normalize(key, parseValue(actual));
        } catch (IllegalArgumentException e) {
            return false;
        }
        return expectedValue.equals(actualValue);
    }

    /**
     * Parses a JSON document into an immutable value tree.
     *
     * <p>Package-private so the parser's escape and error handling can be tested
     * directly without a JSON dependency.
     *
     * @param json the JSON text
     * @return the parsed value
     * @throws IllegalArgumentException when the JSON is malformed
     */
    static Object parse(String json) {
        return parseValue(json);
    }

    private static Value parseValue(String json) {
        Objects.requireNonNull(json, "json");
        return new Parser(json).parseDocument();
    }

    private static Value normalize(String key, Value document) {
        if (!(document instanceof ObjectValue object)) {
            return document;
        }
        int slash = key.indexOf('/');
        if (slash < 0) {
            return document;
        }
        String kind = key.substring(0, slash);
        Map<String, Value> fields = new LinkedHashMap<>(object.fields());
        switch (kind) {
            case "relation" -> {
                normalizeField(fields, "view_definition", CatalogDocument::normalizeLinesSql);
                normalizeField(fields, "partition_key", CatalogDocument::normalizeSql);
                normalizeField(fields, "partition_bound", CatalogDocument::normalizeSql);
            }
            case "column" -> normalizeField(fields, "default", CatalogDocument::normalizeSql);
            case "constraint" -> normalizeField(fields, "definition", CatalogDocument::normalizeSql);
            case "index" -> normalizeField(fields, "definition", CatalogDocument::normalizeSql);
            case "domain" -> {
                normalizeField(fields, "default", CatalogDocument::normalizeSql);
                normalizeDomainConstraints(fields);
            }
            case "function" -> {
                boolean sqlBody = fields.get("language") instanceof StringValue language
                        && ("sql".equals(language.value()) || "plpgsql".equals(language.value()));
                normalizeField(fields, "definition", value -> normalizeFunctionDefinition(value, sqlBody));
            }
            case "trigger" -> normalizeField(fields, "definition", CatalogDocument::normalizeSql);
            case "policy" -> {
                normalizeField(fields, "using", CatalogDocument::normalizeSql);
                normalizeField(fields, "check", CatalogDocument::normalizeSql);
            }
            default -> {
                // Other catalog kinds contain no SQL-definition fields.
            }
        }
        return new ObjectValue(fields);
    }

    private static void normalizeField(Map<String, Value> fields, String field, UnaryOperator<Value> normalizer) {
        Value value = fields.get(field);
        if (value != null) {
            Value normalized = normalizer.apply(value);
            if (normalized != value) {
                fields.put(field, normalized);
            }
        }
    }

    private static void normalizeDomainConstraints(Map<String, Value> fields) {
        if (!(fields.get("constraints") instanceof ArrayValue constraints)) {
            return;
        }
        List<Value> normalized = new ArrayList<>(constraints.items().size());
        for (Value item : constraints.items()) {
            if (item instanceof ObjectValue constraint) {
                Map<String, Value> constraintFields = new LinkedHashMap<>(constraint.fields());
                normalizeField(constraintFields, "definition", CatalogDocument::normalizeSql);
                normalized.add(new ObjectValue(constraintFields));
            } else {
                normalized.add(item);
            }
        }
        fields.put("constraints", new ArrayValue(normalized));
    }

    private static Value normalizeSql(Value value) {
        if (!(value instanceof StringValue string)) {
            return value;
        }
        return normalizeSqlText(value, string.value());
    }

    private static Value normalizeLinesSql(Value value) {
        String sql = linesText(value);
        return sql == null ? value : normalizeSqlText(value, sql);
    }

    private static Value normalizeSqlText(Value value, String sql) {
        List<String> tokens = canonicalTokens(sql);
        return tokens == null ? value : new NormalizedSql(tokens);
    }

    private static Value normalizeFunctionDefinition(Value value, boolean sqlBody) {
        String sql = linesText(value);
        if (sql == null) {
            return value;
        }
        List<Token> lexed = SqlLexer.tokenize(sql);
        List<String> tokens = new ArrayList<>();
        Token previous = null;
        for (Token token : lexed) {
            if (token.type().isError()) {
                return value;
            }
            if (sqlBody && token.isStringLiteral() && previous != null && previous.matchesKeyword("AS")) {
                List<Token> body = SqlStringLiterals.tokens(token);
                if (body == null) {
                    return value;
                }
                tokens.add("body_begin");
                for (Token bodyToken : body) {
                    if (bodyToken.type().isError()) {
                        return value;
                    }
                    String signature = tokenSignature(bodyToken);
                    if (signature != null) {
                        tokens.add(signature);
                    }
                }
                tokens.add("body_end");
                previous = token;
                continue;
            }
            String signature = tokenSignature(token);
            if (signature != null) {
                tokens.add(signature);
            }
            if (!token.isTrivia()) {
                previous = token;
            }
        }
        return new NormalizedSql(List.copyOf(tokens));
    }

    private static String linesText(Value value) {
        if (!(value instanceof ArrayValue array)) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < array.items().size(); i++) {
            if (!(array.items().get(i) instanceof StringValue line)) {
                return null;
            }
            if (i > 0) {
                text.append('\n');
            }
            text.append(line.value());
        }
        return text.toString();
    }

    private static List<String> canonicalTokens(String sql) {
        List<Token> lexed = SqlLexer.tokenize(sql);
        List<String> tokens = new ArrayList<>();
        for (Token token : lexed) {
            if (token.type().isError()) {
                return null;
            }
            String signature = tokenSignature(token);
            if (signature != null) {
                tokens.add(signature);
            }
        }
        return List.copyOf(tokens);
    }

    private static String tokenSignature(Token token) {
        return switch (token.type()) {
            case WHITESPACE -> null;
            case LINE_COMMENT, DIRECTIVE -> commentSignature("line_comment", token);
            case BLOCK_COMMENT -> commentSignature("block_comment", token);
            default -> signature(token.type().name(), token.text());
        };
    }

    private static String commentSignature(String kind, Token token) {
        return signature(kind, withoutWhitespace(token.text()));
    }

    private static String signature(String kind, String text) {
        return kind + ":" + text.length() + ":" + text;
    }

    private static String withoutWhitespace(String text) {
        StringBuilder stripped = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            if (!isWhitespace(character)) {
                stripped.append(character);
            }
        }
        return stripped.toString();
    }

    private static boolean isWhitespace(char character) {
        return character == ' ' || character == '\t' || character == '\n'
                || character == '\r' || character == '\f' || character == '\u000B'
                || character == '\uFEFF';
    }

    private enum NullValue implements Value {
        NULL
    }

    private sealed interface Value permits ObjectValue, ArrayValue, StringValue, NumberValue, BooleanValue,
            NullValue, NormalizedSql {
    }

    private record ObjectValue(Map<String, Value> fields) implements Value {
        ObjectValue {
            Objects.requireNonNull(fields, "fields");
            fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        }
    }

    private record ArrayValue(List<Value> items) implements Value {
        ArrayValue {
            Objects.requireNonNull(items, "items");
            items = Collections.unmodifiableList(new ArrayList<>(items));
        }
    }

    private record StringValue(String value) implements Value {
        StringValue {
            Objects.requireNonNull(value, "value");
        }
    }

    private record NumberValue(String lexeme) implements Value {
        NumberValue {
            Objects.requireNonNull(lexeme, "lexeme");
        }
    }

    private record BooleanValue(boolean value) implements Value {
    }

    private record NormalizedSql(List<String> tokens) implements Value {
        NormalizedSql {
            tokens = List.copyOf(tokens);
        }
    }

    private static final class Parser {

        private static final int MAX_NESTING_DEPTH = 64;

        private final String json;
        private final int length;
        private int position;
        private int depth;

        private Parser(String json) {
            this.json = json;
            this.length = json.length();
        }

        private static boolean isDigit(char character) {
            return character >= '0' && character <= '9';
        }

        private static int hexValue(char character) {
            if (character >= '0' && character <= '9') {
                return character - '0';
            }
            if (character >= 'a' && character <= 'f') {
                return character - 'a' + 10;
            }
            if (character >= 'A' && character <= 'F') {
                return character - 'A' + 10;
            }
            return -1;
        }

        private void enterNesting() {
            if (depth >= MAX_NESTING_DEPTH) {
                throw error("JSON nesting is too deep");
            }
            depth++;
        }

        private Value parseDocument() {
            Value value = parseValue();
            skipWhitespace();
            if (position != length) {
                throw error("unexpected trailing content");
            }
            return value;
        }

        private Value parseValue() {
            skipWhitespace();
            if (position >= length) {
                throw error("unexpected end of input");
            }
            char character = json.charAt(position);
            return switch (character) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> new StringValue(parseString());
                case 't' -> parseLiteral("true", new BooleanValue(true));
                case 'f' -> parseLiteral("false", new BooleanValue(false));
                case 'n' -> parseLiteral("null", NullValue.NULL);
                default -> {
                    if (character == '-' || isDigit(character)) {
                        yield parseNumber();
                    }
                    throw error("unexpected character");
                }
            };
        }

        private Value parseObject() {
            position++;
            enterNesting();
            try {
                Map<String, Value> fields = new LinkedHashMap<>();
                skipWhitespace();
                if (consume('}')) {
                    return new ObjectValue(fields);
                }
                while (true) {
                    skipWhitespace();
                    if (position >= length || json.charAt(position) != '"') {
                        throw error("expected an object key");
                    }
                    String key = parseString();
                    if (fields.containsKey(key)) {
                        throw error("duplicate object key");
                    }
                    skipWhitespace();
                    expect(':');
                    Value value = parseValue();
                    fields.put(key, value);
                    skipWhitespace();
                    if (position >= length) {
                        throw error("unterminated object");
                    }
                    char separator = json.charAt(position++);
                    if (separator == '}') {
                        return new ObjectValue(fields);
                    }
                    if (separator != ',') {
                        throw error("expected ',' or '}'");
                    }
                }
            } finally {
                depth--;
            }
        }

        private Value parseArray() {
            position++;
            enterNesting();
            try {
                List<Value> items = new ArrayList<>();
                skipWhitespace();
                if (consume(']')) {
                    return new ArrayValue(items);
                }
                while (true) {
                    items.add(parseValue());
                    skipWhitespace();
                    if (position >= length) {
                        throw error("unterminated array");
                    }
                    char separator = json.charAt(position++);
                    if (separator == ']') {
                        return new ArrayValue(items);
                    }
                    if (separator != ',') {
                        throw error("expected ',' or ']'");
                    }
                }
            } finally {
                depth--;
            }
        }

        private String parseString() {
            position++;
            StringBuilder value = new StringBuilder();
            while (position < length) {
                char character = json.charAt(position++);
                if (character == '"') {
                    return value.toString();
                }
                if (character < 0x20) {
                    throw error("unescaped control character in string");
                }
                if (character != '\\') {
                    value.append(character);
                    continue;
                }
                if (position >= length) {
                    throw error("unterminated escape sequence");
                }
                char escape = json.charAt(position++);
                switch (escape) {
                    case '"' -> value.append('"');
                    case '\\' -> value.append('\\');
                    case '/' -> value.append('/');
                    case 'b' -> value.append('\b');
                    case 'f' -> value.append('\f');
                    case 'n' -> value.append('\n');
                    case 'r' -> value.append('\r');
                    case 't' -> value.append('\t');
                    case 'u' -> {
                        if (position + 4 > length) {
                            throw error("incomplete unicode escape");
                        }
                        int code = 0;
                        for (int i = 0; i < 4; i++) {
                            int digit = hexValue(json.charAt(position + i));
                            if (digit < 0) {
                                throw error("invalid unicode escape");
                            }
                            code = code * 16 + digit;
                        }
                        position += 4;
                        value.append((char) code);
                    }
                    default -> throw error("invalid escape sequence");
                }
            }
            throw error("unterminated string");
        }

        private Value parseNumber() {
            int start = position;
            if (json.charAt(position) == '-') {
                position++;
            }
            if (position >= length || !isDigit(json.charAt(position))) {
                throw error("invalid number");
            }
            if (json.charAt(position) == '0') {
                position++;
            } else {
                while (position < length && isDigit(json.charAt(position))) {
                    position++;
                }
            }
            if (position < length && isDigit(json.charAt(position))) {
                throw error("invalid number with a leading zero");
            }
            if (position < length && json.charAt(position) == '.') {
                position++;
                if (position >= length || !isDigit(json.charAt(position))) {
                    throw error("invalid fractional part");
                }
                while (position < length && isDigit(json.charAt(position))) {
                    position++;
                }
            }
            if (position < length && (json.charAt(position) == 'e' || json.charAt(position) == 'E')) {
                position++;
                if (position < length && (json.charAt(position) == '+' || json.charAt(position) == '-')) {
                    position++;
                }
                if (position >= length || !isDigit(json.charAt(position))) {
                    throw error("invalid exponent");
                }
                while (position < length && isDigit(json.charAt(position))) {
                    position++;
                }
            }
            return new NumberValue(json.substring(start, position));
        }

        private Value parseLiteral(String literal, Value value) {
            if (!json.startsWith(literal, position)) {
                throw error("invalid literal");
            }
            position += literal.length();
            return value;
        }

        private void skipWhitespace() {
            while (position < length) {
                char character = json.charAt(position);
                if (character == ' ' || character == '\t' || character == '\n' || character == '\r') {
                    position++;
                } else {
                    break;
                }
            }
        }

        private boolean consume(char expected) {
            if (position < length && json.charAt(position) == expected) {
                position++;
                return true;
            }
            return false;
        }

        private void expect(char expected) {
            if (position >= length || json.charAt(position) != expected) {
                throw error("expected '" + expected + "'");
            }
            position++;
        }

        private IllegalArgumentException error(String message) {
            return new IllegalArgumentException(message + " at JSON offset " + position);
        }
    }
}
