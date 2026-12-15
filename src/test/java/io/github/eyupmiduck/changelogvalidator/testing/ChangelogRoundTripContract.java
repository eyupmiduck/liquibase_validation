package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Contract for a consuming project's live changelog round trip: apply the
 * configured changelog to a scratch database, roll every changeset back in
 * reverse order, assert the managed schemas and objects are gone or restored to
 * the declared baseline, then re-apply and assert the same state comes back.
 *
 * <p>A consumer extends this class, normally without overriding anything, and
 * returns its one {@link ProjectProfile} from {@link #projectProfile()}. The
 * profile supplies the changelog, fixtures, baseline changelogs and the schemas
 * the catalog comparison captures. {@link #prepareBaseline(java.sql.Connection)}
 * adds any non-changelog prerequisite. Override
 * {@link #assertRolledBackBaseline} or {@link #assertReapplied} for
 * project-specific checks; the default compares the catalog of
 * {@link #roundTripSchemas()} before the changelog, after rollback and after
 * re-apply.
 *
 * <p>This is a live Testcontainers test: it belongs in {@code verify}, not in
 * the per-change unit-test loop. It shares the project's one container and
 * creates only a scratch database.
 */
public abstract class ChangelogRoundTripContract extends ChangelogRehearsalTestBase {

    /**
     * Applies the changelog, rolls it back, checks the baseline, and re-applies
     * it, comparing the catalog at each step.
     */
    @Test
    void roundTripsTheChangelog() {
        Collection<String> schemas = roundTripSchemas();
        assertFalse(schemas.isEmpty(), "roundTripSchemas() must not be empty");

        Map<String, String> baseline = CatalogSnapshot.capture(rehearsalOwnerConnection(), schemas);
        assertBaseline(baseline);

        List<Step> steps = new ArrayList<>();
        List<String> applied = applyStepWise(schemas, steps);
        assertFalse(applied.isEmpty(), "the changelog should apply at least one changeset");
        assertApplied(applied);
        Map<String, String> appliedCatalog = CatalogSnapshot.capture(rehearsalOwnerConnection(), schemas);

        if (stepWiseRollback()) {
            List<String> rolledBack = rollbackStepWise(schemas, steps);
            assertEquals(applied.size(), rolledBack.size(),
                    () -> "every applied changeset should roll back; applied=" + applied + ", rolledBack=" + rolledBack);
            assertTrue(rolledBack.containsAll(applied),
                    () -> "rollback should undo every applied changeset; applied=" + applied
                            + ", rolledBack=" + rolledBack);
        } else {
            List<String> rolledBack = rollbackChangelogs();
            assertEquals(applied.size(), rolledBack.size(),
                    () -> "every applied changeset should roll back; applied=" + applied + ", rolledBack=" + rolledBack);
            assertTrue(rolledBack.containsAll(applied),
                    () -> "rollback should undo every applied changeset; applied=" + applied
                            + ", rolledBack=" + rolledBack);
        }

        Map<String, String> rolledBackCatalog = CatalogSnapshot.capture(rehearsalOwnerConnection(), schemas);
        CatalogSnapshot.assertEquivalent(CatalogSnapshot.compare(baseline, rolledBackCatalog));
        assertRolledBackBaseline(baseline, rolledBackCatalog);

        List<String> reapplied = applyChangelogs();
        assertEquals(applied, reapplied, "re-applying should apply the same changesets");
        Map<String, String> reappliedCatalog = CatalogSnapshot.capture(rehearsalOwnerConnection(), schemas);
        CatalogSnapshot.assertEquivalent(CatalogSnapshot.compare(appliedCatalog, reappliedCatalog));
        assertReapplied(appliedCatalog, reappliedCatalog);
    }

    /**
     * Returns whether rollback is compared one changeset at a time. When
     * {@code true} (the default), each changeset is applied individually and
     * rolled back individually, comparing the catalog after every rollback with
     * the catalog captured before that changeset was applied. When {@code false},
     * only the final rolled-back catalog is compared, which a schema-wide
     * {@code DROP ... CASCADE} can mask. Override to {@code false} only for a
     * changelog containing a {@code runAlways} changeset, which is always
     * pending and cannot be stepped.
     *
     * @return {@code true} for step-wise comparison
     */
    protected boolean stepWiseRollback() {
        return true;
    }

    /**
     * Applies the main and fixture changelogs one changeset at a time,
     * recording the catalog captured before each changeset.
     */
    private List<String> applyStepWise(Collection<String> schemas, List<Step> steps) {
        List<String> applied = new ArrayList<>();
        applied.addAll(applyOneByOne(masterResource(), schemas, steps));
        String fixtures = fixturesResource();
        if (fixtures != null && !fixtures.isBlank()) {
            applied.addAll(applyOneByOne(fixtures, schemas, steps));
        }
        return List.copyOf(applied);
    }

    private List<String> applyOneByOne(String resource, Collection<String> schemas, List<Step> steps) {
        List<String> applied = new ArrayList<>();
        try (LiquibaseSession session = LiquibaseSession.open(
                rehearsalOwnerConnection(), trackingSettings(), resource)) {
            int remaining = session.unrunChangeSets().size();
            for (int i = 0; i < remaining; i++) {
                Map<String, String> before = CatalogSnapshot.capture(rehearsalOwnerConnection(), schemas);
                List<String> executed = session.applyOne();
                assertEquals(1, executed.size(),
                        () -> "expected one changeset to apply from " + resource + ", got " + executed);
                String id = executed.getFirst();
                assertFalse(applied.contains(id),
                        () -> "changeset " + id + " applied more than once; a runAlways changeset requires "
                                + "stepWiseRollback() to be disabled");
                applied.add(id);
                steps.add(new Step(id, resource, before));
            }
            assertTrue(session.unrunChangeSets().isEmpty(),
                    () -> "changesets remained unapplied after stepping through " + resource + ": "
                            + session.unrunChangeSets());
        }
        return applied;
    }

    /**
     * Rolls back the applied changesets in reverse order and compares the
     * catalog after each step with the catalog captured before that changeset
     * was applied.
     */
    private List<String> rollbackStepWise(Collection<String> schemas, List<Step> steps) {
        List<String> rolledBack = new ArrayList<>();
        Map<String, LiquibaseSession> sessions = new HashMap<>();
        try {
            for (int i = steps.size() - 1; i >= 0; i--) {
                Step step = steps.get(i);
                LiquibaseSession session = sessions.get(step.resource());
                if (session == null) {
                    session = LiquibaseSession.open(
                            rehearsalOwnerConnection(), trackingSettings(), step.resource());
                    sessions.put(step.resource(), session);
                }
                List<String> undone = session.rollbackOne();
                assertEquals(List.of(step.id()), undone,
                        () -> "expected rollback to undo only changeset " + step.id()
                                + ", got " + undone);
                rolledBack.add(step.id());
                Map<String, String> after = CatalogSnapshot.capture(rehearsalOwnerConnection(), schemas);
                CatalogSnapshot.Report report = CatalogSnapshot.compare(step.before(), after);
                if (!report.equivalent()) {
                    throw new AssertionError("rolling back changeset " + step.id()
                            + " did not restore the catalog captured before it was applied:\n"
                            + report.describe(20));
                }
            }
        } finally {
            for (LiquibaseSession session : sessions.values()) {
                session.close();
            }
        }
        return List.copyOf(rolledBack);
    }

    /**
     * One applied changeset and the catalog captured immediately before it ran.
     */
    private record Step(String id, String resource, Map<String, String> before) {
    }

    /**
     * Checks the database before the changelog runs. The default does nothing;
     * the catalog comparison is the baseline assertion.
     *
     * @param baseline the baseline catalog
     */
    protected void assertBaseline(Map<String, String> baseline) {
    }

    /**
     * Checks the database after the first application. The default does nothing.
     *
     * @param applied the applied changeset ids
     */
    protected void assertApplied(List<String> applied) {
    }

    /**
     * Checks the database after every changeset is rolled back. The default
     * asserts each managed schema exists if and only if it was in the baseline;
     * the full catalog comparison is made before this hook.
     *
     * @param baseline   the baseline catalog
     * @param rolledBack the catalog after rollback
     */
    protected void assertRolledBackBaseline(Map<String, String> baseline, Map<String, String> rolledBack) {
        for (String schema : managedSchemas()) {
            String key = "schema/" + schema;
            assertEquals(baseline.containsKey(key), rolledBack.containsKey(key),
                    () -> "schema " + schema + " should be "
                            + (baseline.containsKey(key) ? "restored to the baseline" : "gone after rollback"));
        }
    }

    /**
     * Checks the database after re-applying the changelog. The default asserts
     * every managed schema exists; the full catalog comparison is made before
     * this hook.
     *
     * @param applied   the catalog after the first application
     * @param reapplied the catalog after re-applying
     */
    protected void assertReapplied(Map<String, String> applied, Map<String, String> reapplied) {
        for (String schema : managedSchemas()) {
            assertTrue(reapplied.containsKey("schema/" + schema),
                    () -> "schema " + schema + " should exist after re-applying");
        }
    }
}
