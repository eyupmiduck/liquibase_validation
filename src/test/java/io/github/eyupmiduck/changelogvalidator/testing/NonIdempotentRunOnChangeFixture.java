package io.github.eyupmiduck.changelogvalidator.testing;

/**
 * A deliberately non-idempotent re-apply fixture: its only changeset is
 * {@code runOnChange} and executes {@code CREATE TABLE}, so forcing the second
 * run to re-execute it must fail the contract.
 */
final class NonIdempotentRunOnChangeFixture extends ChangelogReapplyContract {

    private static final ProjectProfile PROFILE = ProjectProfile.builder(RehearsalFixture.CONFIGURATION)
            .managedSchemas("public")
            .build();

    @Override
    protected ProjectProfile projectProfile() {
        return PROFILE;
    }

    @Override
    protected String masterResource() {
        return "testing/rehearsal/run-on-change-non-idempotent/db.changelog-master.xml";
    }

    @Override
    protected String fixturesResource() {
        return null;
    }
}
