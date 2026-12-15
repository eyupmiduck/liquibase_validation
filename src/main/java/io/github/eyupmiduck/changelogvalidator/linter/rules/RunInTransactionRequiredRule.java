package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.Rule;
import io.github.eyupmiduck.changelogvalidator.linter.RuleContext;
import io.github.eyupmiduck.changelogvalidator.linter.Severity;
import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.sql.TransactionForbiddenClassifier;
import io.github.eyupmiduck.changelogvalidator.linter.sql.TransactionForbiddenClassifier.Classification;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Requires a changeset that contains a statement PostgreSQL forbids inside a
 * transaction block to set {@code runInTransaction="false"}.
 *
 * <p>Applies to forward and rollback SQL, because {@code runInTransaction}
 * governs the whole changeset. A changeset that already sets it to false is left
 * to the single-statement rule.
 */
public final class RunInTransactionRequiredRule implements Rule {

    /**
     * The rule id.
     */
    public static final String ID = "changeset-run-in-transaction-required";

    private final Integer pgVersion;
    private final Set<String> committingProcedures;

    /**
     * Creates the rule with an unknown PostgreSQL version and no configured
     * committing procedures.
     */
    public RunInTransactionRequiredRule() {
        this(null, Set.of());
    }

    /**
     * Creates the rule with no configured committing procedures.
     *
     * @param pgVersion the PostgreSQL major version for version-gated statements,
     *                  or null when unknown
     */
    public RunInTransactionRequiredRule(Integer pgVersion) {
        this(pgVersion, Set.of());
    }

    /**
     * Creates the rule.
     *
     * @param pgVersion            the PostgreSQL major version for version-gated
     *                             statements, or null when unknown
     * @param committingProcedures glob patterns for committing {@code CALL}s
     */
    public RunInTransactionRequiredRule(Integer pgVersion, Set<String> committingProcedures) {
        this.pgVersion = pgVersion;
        this.committingProcedures = Set.copyOf(committingProcedures);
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
        if (!context.changeSet().runInTransaction() || !RuleSupport.appliesToPostgres(context.changeSet())) {
            return List.of();
        }
        List<Violation> violations = new ArrayList<>();
        collect(context.forward(), violations);
        collect(context.rollback(), violations);
        return List.copyOf(violations);
    }

    private void collect(List<SqlUnit> units, List<Violation> violations) {
        TransactionForbiddenClassifier.State state = new TransactionForbiddenClassifier.State();
        for (SqlUnit unit : units) {
            if (!RuleSupport.appliesToPostgres(unit)) {
                continue;
            }
            for (Classification classification : TransactionForbiddenClassifier.classify(
                    unit.tokens(), unit.commands(), pgVersion, committingProcedures, state)) {
                Token token = RuleSupport.firstToken(unit, classification.statement());
                String statement = RuleSupport.display(classification.family());
                violations.add(new Violation(
                        statement,
                        statement + " cannot run inside a transaction; set runInTransaction=\"false\" on the changeset",
                        "Set runInTransaction=\"false\" and make this statement the changeset's only statement.",
                        unit.file(), token.line(), token.column()));
            }
        }
    }

    @Override
    public String description() {
        return "a transaction-forbidden statement in a changeset without `runInTransaction=\"false\"`";
    }

    @Override
    public String help() {
        return "Set `runInTransaction=\"false\"` on the changeset, or move the statement into its own changeset.";
    }
}
