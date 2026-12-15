package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.Rule;
import io.github.eyupmiduck.changelogvalidator.linter.RuleContext;
import io.github.eyupmiduck.changelogvalidator.linter.Severity;
import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.sql.TransactionForbiddenClassifier;
import io.github.eyupmiduck.changelogvalidator.linter.sql.TransactionForbiddenClassifier.Classification;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Requires a non-transactional changeset that contains a statement PostgreSQL
 * forbids inside a transaction block to contain that statement and nothing else.
 *
 * <p>{@code runInTransaction="false"} means Liquibase cannot roll a partial
 * failure back, so a changeset with several statements can leave
 * {@code DATABASECHANGELOG} in an invalid state. Forward and rollback SQL are
 * evaluated separately.
 *
 * <p>This rule assumes the run-in-transaction rule has already required
 * {@code runInTransaction="false"}; it only fires on changesets that already
 * set it.
 */
public final class SingleStatementRule implements Rule {

    /**
     * The rule id.
     */
    public static final String ID = "changeset-single-statement";

    private final Integer pgVersion;
    private final Set<String> committingProcedures;

    /**
     * Creates the rule with an unknown PostgreSQL version and no configured
     * committing procedures.
     */
    public SingleStatementRule() {
        this(null, Set.of());
    }

    /**
     * Creates the rule with no configured committing procedures.
     *
     * @param pgVersion the PostgreSQL major version for version-gated statements,
     *                  or null when unknown
     */
    public SingleStatementRule(Integer pgVersion) {
        this(pgVersion, Set.of());
    }

    /**
     * Creates the rule.
     *
     * @param pgVersion            the PostgreSQL major version for version-gated
     *                             statements, or null when unknown
     * @param committingProcedures glob patterns for committing {@code CALL}s
     */
    public SingleStatementRule(Integer pgVersion, Set<String> committingProcedures) {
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
        if (context.changeSet().runInTransaction() || !RuleSupport.appliesToPostgres(context.changeSet())) {
            return List.of();
        }
        List<Violation> violations = new ArrayList<>();
        collect(context.forward(), violations);
        collect(context.rollback(), violations);
        return List.copyOf(violations);
    }

    private void collect(List<SqlUnit> units, List<Violation> violations) {
        List<SqlUnit> applicable = RuleSupport.applicableToPostgres(units);
        int statementCount = applicable.stream().mapToInt(unit -> unit.commands().size()).sum();
        if (statementCount <= 1) {
            return;
        }
        TransactionForbiddenClassifier.State state = new TransactionForbiddenClassifier.State();
        for (SqlUnit unit : applicable) {
            List<Classification> classifications = TransactionForbiddenClassifier.classify(
                    unit.tokens(), unit.commands(), pgVersion, committingProcedures, state);
            Set<TransactionForbiddenClassifier.Family> reportedFamilies =
                    EnumSet.noneOf(TransactionForbiddenClassifier.Family.class);
            for (Classification classification : classifications) {
                if (!reportedFamilies.add(classification.family())) {
                    // Repeated statements of one family stay a single finding, so a
                    // whitelisted family is still a complete suppression of that one.
                    continue;
                }
                Token token = RuleSupport.firstToken(unit, classification.statement());
                String statement = RuleSupport.display(classification.family());
                violations.add(new Violation(
                        statement,
                        statement
                                + " must be the only statement in a runInTransaction=\"false\" changeset (found "
                                + statementCount + " statements)",
                        "Move each statement into its own changeset with runInTransaction=\"false\".",
                        unit.file(), token.line(), token.column()));
            }
        }
    }

    @Override
    public String description() {
        return "a transaction-forbidden statement that is not the only statement in a `runInTransaction=\"false\"` changeset";
    }

    @Override
    public String help() {
        return "Put each statement in its own `runInTransaction=\"false\"` changeset.";
    }
}
