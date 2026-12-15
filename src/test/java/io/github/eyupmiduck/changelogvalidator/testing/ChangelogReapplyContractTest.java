package io.github.eyupmiduck.changelogvalidator.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.engine.JupiterTestEngine;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.testkit.engine.EngineExecutionResults;
import org.junit.platform.testkit.engine.EngineTestKit;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the shared {@link ChangelogReapplyContract} against the library's fixture
 * changelog, so a normal second application is proven to be a no-op, and against
 * a non-idempotent {@code runOnChange} fixture, so the forced re-execution is
 * proven to fail.
 */
class ChangelogReapplyContractTest extends ChangelogReapplyContract {

    @Override
    protected ProjectProfile projectProfile() {
        return RehearsalFixture.PROFILE;
    }

    /**
     * A {@code runOnChange} changeset that cannot run on top of its own previous
     * version fails the contract when the second run is forced to re-execute it.
     */
    @Test
    void forcedRunOnChangeReexecutionReportsANonIdempotentFixture() {
        EngineExecutionResults results = EngineTestKit.engine(new JupiterTestEngine())
                .selectors(DiscoverySelectors.selectClass(NonIdempotentRunOnChangeFixture.class))
                .execute();

        assertEquals(1, results.testEvents().failed().count(),
                () -> "the broken fixture should fail exactly one contract test; failed containers: "
                        + results.containerEvents().failed().count());
        List<String> failures = results.testEvents().failed()
                .map(event -> event.getRequiredPayload(TestExecutionResult.class))
                .map(result -> result.getThrowable().map(Throwable::getMessage).orElse(""))
                .toList();
        assertTrue(failures.getFirst().contains("could not apply the changelog"),
                failures.getFirst());
        assertTrue(failures.getFirst().contains("rehearsal_run_on_change"), failures.getFirst());
    }
}
