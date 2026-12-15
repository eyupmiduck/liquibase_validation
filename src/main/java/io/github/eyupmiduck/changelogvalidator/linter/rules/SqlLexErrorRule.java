package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.Rule;
import io.github.eyupmiduck.changelogvalidator.linter.RuleContext;
import io.github.eyupmiduck.changelogvalidator.linter.Severity;
import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;
import io.github.eyupmiduck.changelogvalidator.linter.model.DoBodies;
import io.github.eyupmiduck.changelogvalidator.linter.model.RoutineBodies;

import java.util.ArrayList;
import java.util.List;

/**
 * Reports SQL the lexer could not classify, such as an unterminated string,
 * dollar quote, quoted identifier or block comment.
 *
 * <p>One {@link TokenType#ERROR} token can swallow the rest of a source, and
 * every token rule then silently sees fewer statements. This rule makes that
 * lexing failure loud instead of letting it look like a clean changeset. It also
 * inspects re-lexed anonymous {@code DO} block bodies and stored-routine bodies.
 *
 * <p>The rule is an error and on by default.
 */
public final class SqlLexErrorRule implements Rule {

    /**
     * The rule id.
     */
    public static final String ID = "sql-lex-error";

    private static String preview(String text) {
        String singleLine = text.replace("\r", "\\r").replace("\n", "\\n");
        return singleLine.length() <= 60 ? singleLine : singleLine.substring(0, 57) + "...";
    }

    private void collectToken(Token token, SqlUnit unit, List<Violation> violations) {
        if (token.type() != TokenType.ERROR) {
            return;
        }
        violations.add(new Violation(
                "lex error",
                "SQL lexer could not classify '" + preview(token.text())
                        + "'; the rest of the source may be hidden from the rules",
                "Fix the unterminated string, comment, identifier or unsupported character.",
                unit.file(), token.line(), token.column()));
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Severity defaultSeverity() {
        return Severity.ERROR;
    }

    @Override
    public List<Violation> check(RuleContext context) {
        if (!RuleSupport.appliesToPostgres(context.changeSet())) {
            return List.of();
        }
        List<Violation> violations = new ArrayList<>();
        collect(context.forward(), violations);
        collect(context.rollback(), violations);
        return List.copyOf(violations);
    }

    private void collect(List<SqlUnit> units, List<Violation> violations) {
        for (SqlUnit unit : units) {
            if (!RuleSupport.appliesToPostgres(unit)) {
                continue;
            }
            for (Token token : unit.tokens()) {
                collectToken(token, unit, violations);
            }
            for (DoBodies.Body body : DoBodies.find(List.of(unit))) {
                for (Token token : body.tokens()) {
                    collectToken(token, unit, violations);
                }
            }
            for (RoutineBodies.Body body : RoutineBodies.find(List.of(unit))) {
                if (body.kind() == RoutineBodies.Kind.UNKNOWN) {
                    continue;
                }
                for (Token token : body.tokens()) {
                    collectToken(token, unit, violations);
                }
            }
        }
    }

    @Override
    public String description() {
        return "SQL input the lexer could not classify";
    }

    @Override
    public String help() {
        return "Fix the unterminated SQL construct or unsupported character so the rules can see the whole source.";
    }
}
