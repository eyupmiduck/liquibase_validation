package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.Rule;
import io.github.eyupmiduck.changelogvalidator.linter.RuleContext;
import io.github.eyupmiduck.changelogvalidator.linter.Severity;
import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Advises building indexes with {@code CREATE INDEX CONCURRENTLY}, mirroring
 * Squawk's {@code require-concurrent-index-creation}.
 *
 * <p>A plain {@code CREATE INDEX} holds a lock that blocks writes for the whole
 * build; {@code CONCURRENTLY} avoids it (at the cost of a slower, failure-prone
 * build that must run in a {@code runInTransaction="false"} changeset).
 *
 * <p>The rule is opt-in and advisory. It exempts an index whose table is created
 * in the same direction of the same changeset, because a fresh schema
 * legitimately builds its indexes non-concurrently. The exemption is not shared
 * between forward and rollback: the two directions never run together, so a
 * table created in one direction is not fresh when the other direction indexes
 * it. The structured {@code <createIndex>} change type is rendered into a
 * synthetic inline source, so both it and literal {@code CREATE INDEX} SQL are
 * checked, in forward and rollback SQL alike. Schema-qualified and unqualified
 * references to the same table name are reconciled by comparing the final
 * name segment, since the token-level heuristic cannot resolve the default
 * schema.
 */
public final class RequireConcurrentIndexCreationRule implements Rule {

    /**
     * The rule id (Squawk's).
     */
    public static final String ID = "require-concurrent-index-creation";

    /**
     * Returns whether {@code table} is one of the created tables, comparing the
     * final name segment so a qualified and an unqualified reference to the same
     * table match.
     */
    private static boolean isCreated(Set<String> created, String table) {
        return RuleSupport.containsTable(created, table);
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
        if (!RuleSupport.appliesToPostgres(context.changeSet())) {
            return List.of();
        }
        // Each direction is checked against its own CREATE TABLE statements: the
        // two directions never run together, so a table created in one is not
        // fresh when the other indexes it.
        List<SqlUnit> forward = RuleSupport.applicableToPostgres(context.forward());
        List<SqlUnit> rollback = RuleSupport.applicableToPostgres(context.rollback());
        List<Violation> violations = new ArrayList<>();
        collect(forward, ConcurrentIndexes.tablesCreatedIn(forward), violations);
        collect(rollback, ConcurrentIndexes.tablesCreatedIn(rollback), violations);
        return List.copyOf(violations);
    }

    private void collect(List<SqlUnit> units, Set<String> created, List<Violation> violations) {
        for (ConcurrentIndexes.Candidate candidate : ConcurrentIndexes.find(units)) {
            boolean createIndex = candidate.kind() == ConcurrentIndexes.Kind.CREATE;
            boolean addConstraint = candidate.kind() == ConcurrentIndexes.Kind.ADD_UNIQUE
                    || candidate.kind() == ConcurrentIndexes.Kind.ADD_PRIMARY_KEY;
            if ((!createIndex && !addConstraint) || isCreated(created, candidate.table())) {
                continue;
            }
            if (createIndex) {
                violations.add(new Violation(
                        "CREATE INDEX",
                        "CREATE INDEX without CONCURRENTLY blocks writes on " + candidate.table()
                                + " while the index builds",
                        "Build the index with CREATE INDEX CONCURRENTLY in a runInTransaction=\"false\" changeset.",
                        candidate.unit().file(), candidate.token().line(), candidate.token().column()));
            } else {
                boolean unique = candidate.kind() == ConcurrentIndexes.Kind.ADD_UNIQUE;
                String constraint = unique ? "UNIQUE" : "PRIMARY KEY";
                violations.add(new Violation(
                        "ALTER TABLE ... ADD " + constraint,
                        "ADD " + constraint + " builds an index without CONCURRENTLY on " + candidate.table()
                                + ", blocking writes while it builds",
                        "Create a UNIQUE index CONCURRENTLY in a runInTransaction=\"false\" changeset,"
                                + " then add the " + constraint + " constraint with USING INDEX"
                                + " in a separate changeset.",
                        candidate.unit().file(), candidate.token().line(), candidate.token().column()));
            }
        }
    }

    @Override
    public String description() {
        return "a `CREATE [UNIQUE] INDEX` on a table not created in the same changeset,"
                + " or an `ALTER TABLE ... ADD UNIQUE`/`ADD PRIMARY KEY` without `USING INDEX`";
    }

    @Override
    public String help() {
        return "Use `CREATE INDEX CONCURRENTLY` in a `runInTransaction=\"false\"` changeset,"
                + " then add a constraint with `USING INDEX`.";
    }
}
