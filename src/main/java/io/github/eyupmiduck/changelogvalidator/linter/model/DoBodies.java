package io.github.eyupmiduck.changelogvalidator.linter.model;

import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlStringLiterals;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenWords;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatement;

import java.util.ArrayList;
import java.util.List;

/**
 * Extracts anonymous {@code DO $tag$ ... $tag$} block bodies from SQL units and
 * re-lexes each body with absolute offsets, lines and columns.
 *
 * <p>The outer {@code DO} statement exposes its PL/pgSQL body as one
 * {@link TokenType#DOLLAR_STRING} token, so token rules cannot see statements
 * inside it. This helper finds the body token and re-lexes its content so the
 * DDL rules can inspect it while findings still point at the original file.
 */
public final class DoBodies {

    private DoBodies() {
    }

    /**
     * Finds every anonymous {@code DO} block body in {@code units}.
     *
     * @param units the SQL units
     * @return the bodies, in unit then statement order
     */
    public static List<Body> find(List<SqlUnit> units) {
        List<Body> bodies = new ArrayList<>();
        for (SqlUnit unit : units) {
            bodies.addAll(find(unit));
        }
        return List.copyOf(bodies);
    }

    /**
     * Finds every anonymous {@code DO} block body in one unit.
     *
     * @param unit the SQL unit
     * @return the bodies, in statement order
     */
    public static List<Body> find(SqlUnit unit) {
        List<Token> nonTrivia = unit.tokens().stream().filter(token -> !token.isTrivia()).toList();
        List<Body> bodies = new ArrayList<>();
        int from = 0;
        for (SqlStatement statement : unit.commands()) {
            while (from < nonTrivia.size()
                    && nonTrivia.get(from).endOffset() <= statement.startOffset()) {
                from++;
            }
            int to = from;
            while (to < nonTrivia.size() && nonTrivia.get(to).endOffset() <= statement.endOffset()) {
                to++;
            }
            bodies.addAll(bodiesInCommand(unit, nonTrivia.subList(from, to)));
            from = to;
        }
        return List.copyOf(bodies);
    }

    private static List<Body> bodiesInCommand(SqlUnit unit, List<Token> tokens) {
        List<Body> bodies = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            if (!tokens.get(i).matchesKeyword("DO")) {
                continue;
            }
            if (i > 0 && !isPunctuation(tokens.get(i - 1), ";")) {
                continue;
            }
            int cursor = i + 1;
            if (TokenWords.at(tokens, cursor, "LANGUAGE")) {
                cursor++;
                if (cursor < tokens.size() && isLanguageName(tokens.get(cursor))) {
                    cursor++;
                }
            }
            if (cursor >= tokens.size()) {
                continue;
            }
            Token bodyToken = tokens.get(cursor);
            if (!isBodyLiteral(bodyToken)) {
                continue;
            }
            Body body = body(unit, bodyToken);
            if (body != null) {
                bodies.add(body);
            }
            i = cursor;
        }
        return bodies;
    }

    private static boolean isLanguageName(Token token) {
        return token.type() == TokenType.WORD
                || token.type() == TokenType.QUOTED_IDENTIFIER
                || token.isStringLiteral();
    }

    private static boolean isBodyLiteral(Token token) {
        return token.type() == TokenType.DOLLAR_STRING
                || token.type() == TokenType.STRING
                || token.type() == TokenType.E_STRING;
    }

    private static boolean isPunctuation(Token token, String punctuation) {
        return token.type() == TokenType.PUNCTUATION && punctuation.equals(token.text());
    }

    private static Body body(SqlUnit unit, Token bodyToken) {
        List<Token> tokens = SqlStringLiterals.tokens(bodyToken);
        if (tokens == null) {
            return null;
        }
        return new Body(unit, tokens);
    }

    /**
     * One anonymous {@code DO} block body.
     *
     * @param unit   the SQL unit the block came from
     * @param tokens the body tokens, with absolute offsets, lines and columns
     */
    public record Body(SqlUnit unit, List<Token> tokens) {

        /**
         * Validates and copies the body components.
         */
        public Body {
            java.util.Objects.requireNonNull(unit, "unit");
            java.util.Objects.requireNonNull(tokens, "tokens");
            tokens = List.copyOf(tokens);
        }
    }
}
