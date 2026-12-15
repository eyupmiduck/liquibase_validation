package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract for a consuming project's live re-apply: apply the configured
 * changelog twice. Before the second run every applied {@code runOnChange}
 * changeset is marked changed, so it re-executes exactly as it would after a
 * real edit; the second run must not error and must leave the catalog unchanged.
 * The remaining changesets must be a no-op, proving that the changelog is
 * recorded, repeatable and safe to re-run.
 *
 * <p>A consumer extends this class, normally without overriding anything, and
 * returns its one {@link ProjectProfile} from {@link #projectProfile()}. The
 * profile supplies the changelog and fixtures. A project with a deliberate
 * {@code runAlways} changeset can override {@link #repeatableChangeSetIds()} to
 * name the ids the second run may apply, but the default is strict. Override
 * {@link #reExecutesRunOnChangeChangesets()} to {@code false} to check only the
 * recorded no-op behavior.
 *
 * <p>This is a live Testcontainers test: it belongs in {@code verify}, not in
 * the per-change unit-test loop. It shares the project's one container and
 * creates only a scratch database.
 */
public abstract class ChangelogReapplyContract extends ChangelogRehearsalTestBase {

    /**
     * Applies the changelog and fixtures, forces {@code runOnChange} changesets
     * to re-execute, applies again, and asserts the second run changed no catalog
     * object and applied only the permitted changesets.
     */
    @Test
    void secondApplicationIsANoOp() {
        List<String> first = applyChangelogs();
        assertFalse(first.isEmpty(), "the changelog should apply at least one changeset");
        assertFirstApplication(first);

        Map<String, String> before = CatalogSnapshot.capture(
                rehearsalOwnerConnection(), roundTripSchemas());
        List<String> forced = reExecutesRunOnChangeChangesets()
                ? forceRunOnChangeReexecution()
                : List.of();
        List<String> second = applyChangelogs();
        List<String> permitted = new ArrayList<>(repeatableChangeSetIds());
        permitted.addAll(forced);
        List<String> unexpected = second.stream()
                .filter(id -> !permitted.contains(id))
                .toList();
        assertTrue(unexpected.isEmpty(),
                () -> "re-applying should apply no changeset except the forced runOnChange ids "
                        + forced + ", but applied " + unexpected + " (first run: " + first + ")");
        assertTrue(second.containsAll(forced),
                () -> "every forced runOnChange changeset should re-execute; expected " + forced
                        + ", second run applied " + second);

        Map<String, String> after = CatalogSnapshot.capture(
                rehearsalOwnerConnection(), roundTripSchemas());
        CatalogSnapshot.assertEquivalent(CatalogSnapshot.compare(before, after));
        assertSecondApplication(second);
    }

    /**
     * Whether the second run force-re-executes every applied {@code runOnChange}
     * changeset. The default is {@code true}, so a {@code runOnChange} changeset
     * that cannot run on top of its own previous version fails. Override to
     * {@code false} to check only that recorded changesets are a no-op.
     *
     * @return {@code true} to force {@code runOnChange} re-execution
     */
    protected boolean reExecutesRunOnChangeChangesets() {
        return true;
    }

    /**
     * The changeset ids the second run may apply because they are deliberately
     * {@code runAlways}. The default is empty, so any repeated changeset fails.
     *
     * @return the allowed repeated ids
     */
    protected List<String> repeatableChangeSetIds() {
        return List.of();
    }

    /**
     * Checks the database after the first application. The default does nothing.
     *
     * @param applied the applied changeset ids
     */
    protected void assertFirstApplication(List<String> applied) {
    }

    /**
     * Checks the database after the second, no-op application. The default does
     * nothing.
     *
     * @param applied the changesets the second run applied (empty unless a
     *                repeatable changeset was allowed)
     */
    protected void assertSecondApplication(List<String> applied) {
    }
}
