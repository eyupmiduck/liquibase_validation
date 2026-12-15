package io.github.eyupmiduck.changelogvalidator.linter.model;

import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;

import java.util.*;

/**
 * Extracts the stored-routine bodies from SQL units and re-lexes each body with
 * absolute offsets, lines and columns.
 *
 * <p>The outer {@code CREATE FUNCTION}/{@code CREATE PROCEDURE} statement hides
 * its body inside a string literal or an SQL-standard body. This helper parses
 * the declaration header (name, parameters and {@code RETURNS TABLE} output
 * columns) independently of the body form, then extracts the body tokens with
 * absolute positions: dollar-quoted and single-quoted {@code AS} bodies are
 * re-lexed, {@code BEGIN ATOMIC ... END} keeps the statement tokens up to its
 * matching {@code END}, and {@code RETURN expr} keeps the tokens of the return
 * expression.
 *
 * <p>A unit with no routine declaration is treated as a bare body and its own
 * tokens are returned, so a hand-written body fragment can still be checked.
 */
public final class RoutineBodies {

    /**
     * First words of multi-word type names that would otherwise be mistaken for
     * an unnamed parameter.
     */
    private static final Set<String> MULTI_WORD_TYPE_STARTS = Set.of(
            "double", "character", "char", "bit", "national", "nchar", "timestamp", "time", "interval");

    /**
     * Continuations of the multi-word type names in {@link #MULTI_WORD_TYPE_STARTS}.
     */
    private static final Set<String> TYPE_CONTINUATIONS = Set.of(
            "precision", "varying", "with", "without",
            "year", "month", "day", "hour", "minute", "second", "to", "character");

    private RoutineBodies() {
    }

    /**
     * Finds every routine body in {@code units}.
     *
     * @param units the SQL units
     * @return the bodies, in unit then declaration order
     */
    public static List<Body> find(List<SqlUnit> units) {
        List<Body> bodies = new ArrayList<>();
        for (SqlUnit unit : units) {
            bodies.addAll(find(unit));
        }
        return List.copyOf(bodies);
    }

    private static List<Body> find(SqlUnit unit) {
        List<Token> tokens = unit.tokens().stream().filter(token -> !token.isTrivia()).toList();
        List<Body> bodies = new ArrayList<>();
        boolean declaration = false;
        for (int i = 0; i < tokens.size(); i++) {
            if (!tokens.get(i).matchesKeyword("CREATE")) {
                continue;
            }
            int cursor = i + 1;
            if (word(tokens, cursor, "OR") && word(tokens, cursor + 1, "REPLACE")) {
                cursor += 2;
            }
            Kind kind = word(tokens, cursor, "FUNCTION") ? Kind.FUNCTION
                    : word(tokens, cursor, "PROCEDURE") ? Kind.PROCEDURE : null;
            if (kind == null) {
                continue;
            }
            String name = qualifiedName(tokens, cursor + 1);
            int open = indexOfPunctuation(tokens, "(", cursor + 1);
            if (open < 0) {
                continue;
            }
            int close = matchingParen(tokens, open);
            if (close < 0) {
                continue;
            }
            List<Parameter> parameters = new ArrayList<>(parameters(tokens, open, close));
            int bodySearchStart = close + 1;
            if (word(tokens, bodySearchStart, "RETURNS") && word(tokens, bodySearchStart + 1, "TABLE")
                    && bodySearchStart + 2 < tokens.size()
                    && isPunctuation(tokens.get(bodySearchStart + 2), "(")) {
                int tableOpen = bodySearchStart + 2;
                int tableClose = matchingParen(tokens, tableOpen);
                if (tableClose < 0) {
                    continue;
                }
                parameters.addAll(tableParameters(tokens, tableOpen, tableClose));
                bodySearchStart = tableClose + 1;
            }
            ParsedBody parsed = parseBody(unit, tokens, bodySearchStart, name, kind,
                    List.copyOf(parameters));
            if (parsed != null) {
                declaration = true;
                bodies.add(parsed.body());
                i = parsed.endIndex() - 1;
            }
        }
        if (!declaration) {
            bodies.add(new Body(unit, null, Kind.UNKNOWN, List.of(), unit.tokens()));
        }
        return List.copyOf(bodies);
    }

    private static ParsedBody parseBody(SqlUnit unit, List<Token> tokens, int from,
                                        String name, Kind kind, List<Parameter> parameters) {
        for (int i = from; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).matchesKeyword("AS")) {
                Token bodyToken = tokens.get(i + 1);
                if (bodyToken.type() == TokenType.DOLLAR_STRING
                        || bodyToken.type() == TokenType.STRING
                        || bodyToken.type() == TokenType.E_STRING) {
                    Body body = literalBody(unit, bodyToken, name, kind, parameters);
                    if (body != null) {
                        return new ParsedBody(body, i + 2);
                    }
                }
            }
        }
        for (int i = from; i + 1 < tokens.size(); i++) {
            if (word(tokens, i, "BEGIN") && word(tokens, i + 1, "ATOMIC")) {
                int end = matchingAtomicEnd(tokens, i);
                if (end >= 0) {
                    List<Token> bodyTokens = slice(unit.tokens(), tokens.get(i).startOffset(),
                            tokens.get(end).endOffset());
                    return new ParsedBody(new Body(unit, name, kind, parameters, bodyTokens), end + 1);
                }
            }
        }
        for (int i = from; i < tokens.size(); i++) {
            if (tokens.get(i).matchesKeyword("RETURN")) {
                int end = returnEnd(tokens, i);
                Token last = tokens.get(end - 1);
                List<Token> bodyTokens = slice(unit.tokens(), tokens.get(i).startOffset(),
                        last.endOffset());
                return new ParsedBody(new Body(unit, name, kind, parameters, bodyTokens), end);
            }
        }
        return null;
    }

    private static int matchingAtomicEnd(List<Token> tokens, int begin) {
        int depth = 0;
        int caseDepth = 0;
        for (int i = begin; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.matchesKeyword("CASE")) {
                caseDepth++;
            } else if (token.matchesKeyword("BEGIN")) {
                depth++;
            } else if (token.matchesKeyword("END")) {
                if (caseDepth > 0) {
                    caseDepth--;
                } else if (depth > 0) {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    private static int returnEnd(List<Token> tokens, int start) {
        int parenDepth = 0;
        for (int i = start; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (isPunctuation(token, "(")) {
                parenDepth++;
            } else if (isPunctuation(token, ")")) {
                if (parenDepth > 0) {
                    parenDepth--;
                }
            } else if (parenDepth == 0 && isPunctuation(token, ";")) {
                return Math.max(i, start + 1);
            }
        }
        return tokens.size();
    }

    private static List<Token> slice(List<Token> all, int startOffset, int endOffset) {
        return all.stream()
                .filter(token -> token.startOffset() >= startOffset && token.endOffset() <= endOffset)
                .toList();
    }

    private static Body literalBody(SqlUnit unit, Token bodyToken, String name, Kind kind,
                                    List<Parameter> parameters) {
        if (bodyToken.type() == TokenType.DOLLAR_STRING) {
            return body(unit, bodyToken, name, kind, parameters);
        }
        String text = bodyToken.text();
        int quote = text.indexOf('\'');
        if (quote < 0 || !text.endsWith("'") || text.length() <= quote + 1) {
            return null;
        }
        String content = text.substring(quote + 1, text.length() - 1).replace("''", "'");
        List<Token> tokens = SqlLexer.tokenize(content,
                bodyToken.startOffset() + quote + 1,
                bodyToken.line(),
                bodyToken.column() + quote + 1);
        return new Body(unit, name, kind, parameters, tokens);
    }

    private record ParsedBody(Body body, int endIndex) {
    }

    private static Body body(SqlUnit unit, Token body, String name, Kind kind, List<Parameter> parameters) {
        String text = body.text();
        int secondDollar = text.indexOf('$', 1);
        if (secondDollar < 0) {
            return null;
        }
        int delimiterLength = secondDollar + 1;
        if (text.length() < delimiterLength * 2) {
            return null;
        }
        String content = text.substring(delimiterLength, text.length() - delimiterLength);
        List<Token> tokens = SqlLexer.tokenize(content,
                body.startOffset() + delimiterLength,
                body.line(),
                body.column() + delimiterLength);
        return new Body(unit, name, kind, parameters, tokens);
    }

    /**
     * Parses the named parameters of a declaration. A segment whose first token is
     * followed by a dot, bracket or opening parenthesis is a type, not a named
     * parameter, and a multi-word type's first word is filtered by a small type
     * vocabulary.
     */
    private static List<Parameter> parameters(List<Token> tokens, int open, int close) {
        List<Parameter> parameters = new ArrayList<>();
        List<Token> segment = new ArrayList<>();
        int depth = 0;
        for (int i = open + 1; i < close; i++) {
            Token token = tokens.get(i);
            if (isPunctuation(token, "(")) {
                depth++;
            } else if (isPunctuation(token, ")")) {
                depth--;
            }
            if (depth == 0 && isPunctuation(token, ",")) {
                addParameter(segment, parameters);
                segment = new ArrayList<>();
            } else {
                segment.add(token);
            }
        }
        addParameter(segment, parameters);
        return List.copyOf(parameters);
    }

    /**
     * Parses {@code RETURNS TABLE (...)} columns as OUT parameters. Table columns
     * are named parameters in PostgreSQL's function signature and follow the
     * declared input parameters.
     */
    private static List<Parameter> tableParameters(List<Token> tokens, int open, int close) {
        List<Parameter> parameters = new ArrayList<>();
        List<Token> segment = new ArrayList<>();
        int depth = 0;
        for (int i = open + 1; i < close; i++) {
            Token token = tokens.get(i);
            if (isPunctuation(token, "(")) {
                depth++;
            } else if (isPunctuation(token, ")")) {
                depth--;
            }
            if (depth == 0 && isPunctuation(token, ",")) {
                addTableParameter(segment, parameters);
                segment = new ArrayList<>();
            } else {
                segment.add(token);
            }
        }
        addTableParameter(segment, parameters);
        return List.copyOf(parameters);
    }

    private static void addTableParameter(List<Token> segment, List<Parameter> parameters) {
        if (segment.size() < 2) {
            return;
        }
        Token name = segment.getFirst();
        String identifier = identifier(name);
        if (identifier != null) {
            parameters.add(new Parameter(identifier, ParameterMode.OUT, name));
        }
    }

    private static void addParameter(List<Token> segment, List<Parameter> parameters) {
        if (segment.isEmpty()) {
            return;
        }
        int cursor = 0;
        ParameterMode mode = ParameterMode.IN;
        if (segment.get(cursor).matchesKeyword("IN")) {
            cursor++;
            // PostgreSQL also spells INOUT as the two tokens IN OUT.
            if (cursor < segment.size() && segment.get(cursor).matchesKeyword("OUT")) {
                mode = ParameterMode.INOUT;
                cursor++;
            }
        } else if (segment.get(cursor).matchesKeyword("OUT")) {
            mode = ParameterMode.OUT;
            cursor++;
        } else if (segment.get(cursor).matchesKeyword("INOUT")) {
            mode = ParameterMode.INOUT;
            cursor++;
        } else if (segment.get(cursor).matchesKeyword("VARIADIC")) {
            mode = ParameterMode.VARIADIC;
            cursor++;
        }
        if (cursor + 1 >= segment.size()) {
            return;
        }
        Token name = segment.get(cursor);
        String identifier = identifier(name);
        if (identifier == null || isUnnamedType(segment, cursor)) {
            return;
        }
        parameters.add(new Parameter(identifier, mode, name));
    }

    /**
     * Returns whether the tokens at {@code cursor} are an unnamed parameter's type
     * rather than a parameter name.
     */
    private static boolean isUnnamedType(List<Token> segment, int cursor) {
        Token second = segment.get(cursor + 1);
        if (second.type() == TokenType.PUNCTUATION
                && (second.text().equals(".") || second.text().equals("[") || second.text().equals("("))) {
            return true;
        }
        // A DEFAULT keyword or '=' right after the candidate means the candidate
        // is the type of an unnamed parameter, not a name: PostgreSQL accepts
        // both spellings of a parameter default.
        if (second.matchesKeyword("DEFAULT") || second.text().equals("=")) {
            return true;
        }
        String first = segment.get(cursor).text().toLowerCase(Locale.ROOT);
        String next = second.text().toLowerCase(Locale.ROOT);
        return MULTI_WORD_TYPE_STARTS.contains(first) && TYPE_CONTINUATIONS.contains(next);
    }

    private static String qualifiedName(List<Token> tokens, int start) {
        if (start < 0 || start >= tokens.size()) {
            return null;
        }
        String first = identifier(tokens.get(start));
        if (first == null) {
            return null;
        }
        StringBuilder name = new StringBuilder(first);
        int i = start + 1;
        while (i + 1 < tokens.size() && isPunctuation(tokens.get(i), ".")) {
            String next = identifier(tokens.get(i + 1));
            if (next == null) {
                break;
            }
            name.append('.').append(next);
            i += 2;
        }
        return name.toString();
    }

    private static String identifier(Token token) {
        return switch (token.type()) {
            case WORD -> token.text().toLowerCase(Locale.ROOT);
            case QUOTED_IDENTIFIER -> token.identifier();
            default -> null;
        };
    }

    private static int matchingParen(List<Token> tokens, int open) {
        int depth = 0;
        for (int i = open; i < tokens.size(); i++) {
            if (isPunctuation(tokens.get(i), "(")) {
                depth++;
            } else if (isPunctuation(tokens.get(i), ")")) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int indexOf(List<Token> tokens, String keyword, int from) {
        for (int i = from; i < tokens.size(); i++) {
            if (tokens.get(i).matchesKeyword(keyword)) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfPunctuation(List<Token> tokens, String punctuation, int from) {
        for (int i = from; i < tokens.size(); i++) {
            if (isPunctuation(tokens.get(i), punctuation)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean word(List<Token> tokens, int index, String keyword) {
        return index < tokens.size() && tokens.get(index).matchesKeyword(keyword);
    }

    private static boolean isPunctuation(Token token, String punctuation) {
        return token.type() == TokenType.PUNCTUATION && punctuation.equals(token.text());
    }

    /**
     * The routine declaration kind.
     */
    public enum Kind {

        /**
         * A {@code CREATE FUNCTION} body.
         */
        FUNCTION,

        /**
         * A {@code CREATE PROCEDURE} body.
         */
        PROCEDURE,

        /**
         * A bare body with no declaration.
         */
        UNKNOWN
    }

    /**
     * The parameter mode.
     */
    public enum ParameterMode {

        /**
         * An input parameter (the default).
         */
        IN,

        /**
         * An output parameter.
         */
        OUT,

        /**
         * An input/output parameter.
         */
        INOUT,

        /**
         * A variadic input parameter.
         */
        VARIADIC
    }

    /**
     * One extracted routine body.
     *
     * @param unit       the SQL unit the body came from
     * @param name       the schema-qualified routine name when the declaration
     *                   names one, otherwise {@code null} (a bare body)
     * @param kind       the declaration kind, or {@link Kind#UNKNOWN} for a bare body
     * @param parameters the declared parameters, in declaration order; empty for a
     *                   bare body
     * @param tokens     the body tokens, with absolute offsets, lines and columns
     */
    public record Body(SqlUnit unit, String name, Kind kind, List<Parameter> parameters, List<Token> tokens) {

        /**
         * Validates the required components.
         */
        public Body {
            Objects.requireNonNull(unit, "unit");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(parameters, "parameters");
            Objects.requireNonNull(tokens, "tokens");
            parameters = List.copyOf(parameters);
            tokens = List.copyOf(tokens);
        }
    }

    /**
     * A declared routine parameter.
     *
     * @param name  the parameter name: lower-cased for an unquoted identifier,
     *              as written for a quoted identifier
     * @param mode  the parameter mode
     * @param token the token the name came from
     */
    public record Parameter(String name, ParameterMode mode, Token token) {

        /**
         * Validates the required components.
         */
        public Parameter {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(token, "token");
        }
    }
}
