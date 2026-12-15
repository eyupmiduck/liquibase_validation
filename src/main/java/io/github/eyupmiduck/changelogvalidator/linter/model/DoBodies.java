package io.github.eyupmiduck.changelogvalidator.linter.model;

import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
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
        for (SqlStatement statement : unit.commands()) {
            List<Token> tokens = TokenWords.within(nonTrivia, statement.startOffset(), statement.endOffset());
            if (tokens.isEmpty() || !tokens.getFirst().matchesKeyword("DO")) {
                continue;
            }
            int cursor = 1;
            if (TokenWords.at(tokens, cursor, "LANGUAGE")) {
                cursor++;
                if (cursor < tokens.size() && isIdentifier(tokens.get(cursor))) {
                    cursor++;
                }
            }
            if (cursor >= tokens.size()) {
                continue;
            }
            Token bodyToken = tokens.get(cursor);
            if (bodyToken.type() != TokenType.DOLLAR_STRING) {
                continue;
            }
            Body body = body(unit, bodyToken);
            if (body != null) {
                bodies.add(body);
            }
        }
        return List.copyOf(bodies);
    }

    private static boolean isIdentifier(Token token) {
        return token.type() == TokenType.WORD || token.type() == TokenType.QUOTED_IDENTIFIER;
    }

    private static Body body(SqlUnit unit, Token bodyToken) {
        String text = bodyToken.text();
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
                bodyToken.startOffset() + delimiterLength,
                bodyToken.line(),
                bodyToken.column() + delimiterLength);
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
