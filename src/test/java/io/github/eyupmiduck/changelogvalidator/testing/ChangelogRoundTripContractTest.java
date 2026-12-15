package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.engine.JupiterTestEngine;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.testkit.engine.EngineExecutionResults;
import org.junit.platform.testkit.engine.EngineTestKit;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the shared {@link ChangelogRoundTripContract} against the library's
 * fixture changelog, so the inherited round-trip logic, the fixture rollback and
 * the profile's baseline changelog are exercised here too.
 */
class ChangelogRoundTripContractTest extends ChangelogRoundTripContract {

    @Override
    protected ProjectProfile projectProfile() {
        return RehearsalFixture.PROFILE;
    }

    /**
     * A constraint rollback that does nothing is caught even though a later
     * {@code DROP SCHEMA ... CASCADE} makes the final catalog match the baseline.
     */
    @Test
    void stepWiseRollbackReportsAChangesetMaskedByCascade() {
        EngineExecutionResults results = EngineTestKit.engine(new JupiterTestEngine())
                .selectors(DiscoverySelectors.selectClass(StepWiseMaskedRollbackFixture.class))
                .execute();

        assertEquals(1, results.testEvents().failed().count(),
                () -> "the broken fixture should fail exactly one contract test; failed containers: "
                        + results.containerEvents().failed().count());
        List<Throwable> failures = results.testEvents().failed()
                .map(event -> event.getRequiredPayload(TestExecutionResult.class))
                .map(result -> result.getThrowable().orElseThrow())
                .toList();
        assertTrue(failures.getFirst().getMessage().contains("003-add-constraint"),
                failures.getFirst().getMessage());
        assertTrue(failures.getFirst().getMessage().contains("constraint/stepwise_app.items.items_id_positive"),
                failures.getFirst().getMessage());
    }

    /**
     * The installed baseline schema survives the rollback, while the changelog's
     * own schema and the fixture schema are gone.
     */
    @Override
    protected void assertRolledBackBaseline(Map<String, String> baseline, Map<String, String> rolledBack) {
        super.assertRolledBackBaseline(baseline, rolledBack);
        assertTrue(rolledBack.containsKey("schema/roundtrip_baseline"),
                "the baseline changelog's schema should survive the rollback");
        assertFalse(rolledBack.containsKey("schema/roundtrip_app"),
                "the changelog's schema should be gone after rollback");
        assertFalse(rolledBack.containsKey("schema/roundtrip_fixtures"),
                "the fixture changelog's schema should be gone after rollback");
    }
}
