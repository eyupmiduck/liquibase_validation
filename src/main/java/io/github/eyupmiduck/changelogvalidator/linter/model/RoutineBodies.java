package io.github.eyupmiduck.changelogvalidator.linter.model;

import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlStringLiterals;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatement;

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

    /**
     * Finds every routine body in one unit.
     *
     * @param unit the SQL unit
     * @return the bodies, in declaration order
     */
    public static List<Body> find(SqlUnit unit) {
        List<Token> tokens = unit.tokens().stream().filter(token -> !token.isTrivia()).toList();
        // A routine-body source is not split by Liquibase, so its statement list
        // is the whole body. For ordinary SQL, the derived commands are the
        // individual statements a token-level rule must not cross.
        List<SqlStatement> commands = unit.source().kind() == SqlSource.Kind.ROUTINE_BODY
                ? unit.statements() : unit.commands();
        List<Body> bodies = new ArrayList<>();
        boolean declaration = false;
        int commandCursor = 0;
        for (int i = 0; i < tokens.size(); i++) {
            if (!tokens.get(i).matchesKeyword("CREATE")) {
                continue;
            }
            while (commandCursor < commands.size()
                    && commands.get(commandCursor).endOffset() <= tokens.get(i).startOffset()) {
                commandCursor++;
            }
            SqlStatement command = commandCursor < commands.size()
                    && commands.get(commandCursor).startOffset() <= tokens.get(i).startOffset()
                    && tokens.get(i).endOffset() <= commands.get(commandCursor).endOffset()
                    ? commands.get(commandCursor) : null;
            int commandLimit = limit(tokens, i, command == null
                    ? Integer.MAX_VALUE : command.endOffset());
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
            int open = indexOfPunctuation(tokens, "(", cursor + 1, commandLimit);
            if (open < 0) {
                continue;
            }
            int close = matchingParen(tokens, open, commandLimit);
            if (close < 0) {
                continue;
            }
            List<Parameter> parameters = new ArrayList<>(parameters(tokens, open, close));
            int bodySearchStart = close + 1;
            if (word(tokens, bodySearchStart, "RETURNS") && word(tokens, bodySearchStart + 1, "TABLE")
                    && bodySearchStart + 2 < commandLimit
                    && isPunctuation(tokens.get(bodySearchStart + 2), "(")) {
                int tableOpen = bodySearchStart + 2;
                int tableClose = matchingParen(tokens, tableOpen, commandLimit);
                if (tableClose < 0) {
                    continue;
                }
                parameters.addAll(tableParameters(tokens, tableOpen, tableClose));
                bodySearchStart = tableClose + 1;
            }
            ParsedBody parsed = parseBody(unit, tokens, bodySearchStart, commandLimit, name, kind,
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

    private static int limit(List<Token> tokens, int from, int endOffset) {
        if (endOffset == Integer.MAX_VALUE) {
            return tokens.size();
        }
        for (int i = from; i < tokens.size(); i++) {
            if (tokens.get(i).startOffset() >= endOffset) {
                return i;
            }
        }
        return tokens.size();
    }

    private static ParsedBody parseBody(SqlUnit unit, List<Token> tokens, int from, int limit,
                                        String name, Kind kind, List<Parameter> parameters) {
        for (int i = from; i < limit; i++) {
            Token token = tokens.get(i);
            if (token.matchesKeyword("AS") && i + 1 < limit) {
                Token bodyToken = tokens.get(i + 1);
                if (bodyToken.type() == TokenType.DOLLAR_STRING
                        || bodyToken.type() == TokenType.STRING
                        || bodyToken.type() == TokenType.E_STRING) {
                    Body body = literalBody(unit, bodyToken, name, kind, parameters);
                    if (body != null) {
                        return new ParsedBody(body, i + 2);
                    }
                }
            } else if (token.matchesKeyword("BEGIN") && i + 1 < limit
                    && tokens.get(i + 1).matchesKeyword("ATOMIC")) {
                int end = matchingAtomicEnd(tokens, i, limit);
                if (end >= 0) {
                    List<Token> bodyTokens = relex(unit, tokens.get(i), tokens.get(end));
                    return new ParsedBody(new Body(unit, name, kind, parameters, bodyTokens), end + 1);
                }
            } else if (token.matchesKeyword("RETURN")) {
                int end = returnEnd(tokens, i, limit);
                Token last = tokens.get(end - 1);
                List<Token> bodyTokens = relex(unit, tokens.get(i), last);
                return new ParsedBody(new Body(unit, name, kind, parameters, bodyTokens), end);
            }
        }
        return null;
    }

    private static int matchingAtomicEnd(List<Token> tokens, int begin, int limit) {
        List<String> constructs = new ArrayList<>();
        int beginCount = 0;
        for (int i = begin; i < limit; i++) {
            Token token = tokens.get(i);
            if (token.matchesKeyword("CASE")) {
                constructs.add("CASE");
            } else if (token.matchesKeyword("BEGIN")) {
                constructs.add("BEGIN");
                beginCount++;
            } else if (token.matchesKeyword("END")) {
                Token next = i + 1 < limit ? tokens.get(i + 1) : null;
                if (next != null && next.type() == TokenType.WORD
                        && (next.matchesKeyword("IF") || next.matchesKeyword("LOOP")
                        || next.matchesKeyword("WHILE") || next.matchesKeyword("FOR"))) {
                    i++;
                    continue;
                }
                if (next != null && next.matchesKeyword("CASE")) {
                    if (!constructs.isEmpty() && "CASE".equals(constructs.getLast())) {
                        constructs.removeLast();
                    }
                    i++;
                    continue;
                }
                if (!constructs.isEmpty()) {
                    String popped = constructs.removeLast();
                    if ("BEGIN".equals(popped)) {
                        beginCount--;
                        if (beginCount == 0) {
                            return i;
                        }
                    }
                }
            }
        }
        return -1;
    }

    private static int returnEnd(List<Token> tokens, int start, int limit) {
        int parenDepth = 0;
        for (int i = start; i < limit; i++) {
            Token token = tokens.get(i);
            if (isPunctuation(token, "(")) {
                parenDepth++;
            } else if (isPunctuation(token, ")")) {
                if (parenDepth > 0) {
                    parenDepth--;
                }
            } else if (parenDepth == 0 && (isPunctuation(token, ";")
                    || isImplicitDelimiter(tokens, i, limit))) {
                return Math.max(i, start + 1);
            }
        }
        return limit;
    }

    private static boolean isImplicitDelimiter(List<Token> tokens, int index, int limit) {
        Token token = tokens.get(index);
        if (!token.matchesKeyword("GO")
                && !(token.type() == TokenType.OPERATOR && token.text().equals("/"))) {
            return false;
        }
        Token previous = index > 0 ? tokens.get(index - 1) : null;
        Token next = index + 1 < limit ? tokens.get(index + 1) : null;
        return (previous == null || previous.line() < token.line())
                && (next == null || next.line() > token.line());
    }

    private static List<Token> relex(SqlUnit unit, Token first, Token last) {
        String sql = unit.sql();
        int start = first.startOffset();
        int end = last.endOffset();
        if (start < 0 || end > sql.length() || start > end) {
            return List.of();
        }
        return SqlLexer.tokenize(sql.substring(start, end), start, first.line(), first.column());
    }

    private static Body literalBody(SqlUnit unit, Token bodyToken, String name, Kind kind,
                                    List<Parameter> parameters) {
        List<Token> tokens = SqlStringLiterals.tokens(bodyToken);
        if (tokens == null) {
            return null;
        }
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

    private static int matchingParen(List<Token> tokens, int open, int limit) {
        int depth = 0;
        for (int i = open; i < limit; i++) {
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

    private static int indexOfPunctuation(List<Token> tokens, String punctuation, int from,
                                          int limit) {
        for (int i = from; i < limit; i++) {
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

    private record ParsedBody(Body body, int endIndex) {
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
