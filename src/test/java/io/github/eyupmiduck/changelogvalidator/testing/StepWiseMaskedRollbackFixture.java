package io.github.eyupmiduck.changelogvalidator.testing;

/**
 * A deliberately broken round-trip fixture: the schema rollback drops the
 * schema with {@code CASCADE}, so the no-op rollback of the constraint
 * changeset is invisible to the final end-state comparison and only the
 * step-wise comparison can report it.
 */
final class StepWiseMaskedRollbackFixture extends ChangelogRoundTripContract {

    private static final ProjectProfile PROFILE = ProjectProfile.builder(RehearsalFixture.CONFIGURATION)
            .managedSchemas("stepwise_app")
            .build();

    @Override
    protected ProjectProfile projectProfile() {
        return PROFILE;
    }

    @Override
    protected String masterResource() {
        return "testing/rehearsal/stepwise-masked-rollback/db.changelog-master.xml";
    }

    @Override
    protected String fixturesResource() {
        return null;
    }
}
