package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.Rule;
import io.github.eyupmiduck.changelogvalidator.linter.RuleContext;
import io.github.eyupmiduck.changelogvalidator.linter.Severity;
import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatement;

import java.util.List;

/**
 * Reports a changeset that declares no rollback, so a deployment cannot be
 * reverted cleanly.
 *
 * <p>The rule is advisory (warning) and opt-in: a project lists it under
 * {@code include} when it wants the check. It enforces an <em>explicit</em>
 * rollback, even for structured changes (for example {@code <createTable>})
 * that Liquibase can invert automatically; an empty {@code <rollback/>} accepts
 * such a change under this policy. A changeset is accepted when it declares a
 * {@code <rollback>} block, including an empty one and one that references
 * another changeset ({@code <rollback changeSetId="..."/>}), or when it is a
 * {@code runOnChange} changeset whose body is a stored routine (re-running the
 * body replaces it, so a rollback is not required to reverse it).
 *
 * <p>A rollback that only partially inverts the forward change is the concern of
 * the opt-in {@link RequireRollbackParityRule}.
 */
public final class RequireRollbackRule implements Rule {

    /**
     * The rule id.
     */
    public static final String ID = "changeset-rollback-required";

    private static boolean isRoutineBody(RuleContext context) {
        // A changeset can mix sources for different databases; only the ones
        // PostgreSQL runs determine whether the body is a routine. Every
        // top-level statement must be part of a routine definition (a CREATE
        // FUNCTION/PROCEDURE, ALTER FUNCTION/PROCEDURE or COMMENT ON one); a
        // top-level DDL statement in a createProcedure file is not exempt.
        List<SqlUnit> applicable = RuleSupport.applicableToPostgres(context.forward());
        if (applicable.isEmpty()) {
            return false;
        }
        boolean routine = false;
        for (SqlUnit unit : applicable) {
            for (SqlStatement statement : unit.commands()) {
                List<Token> tokens = RuleSupport.nonTriviaWithin(unit.tokens(), statement);
                if (tokens.isEmpty()) {
                    continue;
                }
                if (!RuleSupport.isRoutineDefinitionStatement(tokens)) {
                    return false;
                }
                if (RuleSupport.isRoutineDeclaration(tokens)) {
                    routine = true;
                }
            }
        }
        return routine;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Severity defaultSeverity() {
        return Severity.WARNING;
    }

    @Override
    public boolean enabledByDefault() {
        return false;
    }

    @Override
    public List<Violation> check(RuleContext context) {
        if (!RuleSupport.appliesToPostgres(context.changeSet())
                || !RuleSupport.hasPostgresSource(context.changeSet())) {
            return List.of();
        }
        if (context.changeSet().rollbackDefined()) {
            return List.of();
        }
        if (context.changeSet().runOnChange() && isRoutineBody(context)) {
            return List.of();
        }
        return List.of(new Violation(
                "changeset has no rollback",
                "Add a <rollback> block that reverses the change, or an empty <rollback/> when the change needs none.",
                context.changeSet().changelogFile(), context.changeSet().line(), 1));
    }

    @Override
    public String description() {
        return "a changeset with no `<rollback>`";
    }

    @Override
    public String help() {
        return "Add a `<rollback>` block that reverses the change, or an empty `<rollback/>` when none is needed.";
    }
}
