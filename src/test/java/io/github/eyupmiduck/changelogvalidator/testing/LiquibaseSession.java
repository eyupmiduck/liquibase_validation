package io.github.eyupmiduck.changelogvalidator.testing;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.change.CheckSum;
import liquibase.changelog.ChangeSet;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.LiquibaseException;
import liquibase.resource.ClassLoaderResourceAccessor;
import liquibase.resource.ResourceAccessor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * A Liquibase run against one connection, exposing the operations the live
 * changelog contracts need: list the pending changesets, apply them, and roll
 * back every applied changeset in reverse order.
 *
 * <p>The session wraps the caller's connection in a view whose {@code close()} is
 * a no-op, so closing the session never closes the connection the test still
 * owns. That makes it safe to open a session per changelog (the main changelog
 * and its fixture/install changelog) on the same connection.
 *
 * <p>The returned change-set ids are those Liquibase itself reports as unrendered
 * before an update, so a session does not have to parse the changeset XML.
 */
public final class LiquibaseSession implements AutoCloseable {

    private final Database database;
    private final Liquibase liquibase;

    private LiquibaseSession(Database database, Liquibase liquibase) {
        this.database = database;
        this.liquibase = liquibase;
    }

    /**
     * Opens a session for a changelog on the test classpath.
     *
     * @param connection     the owner connection
     * @param tracking       the Liquibase tracking settings
     * @param masterResource the changelog master resource, relative to the
     *                       classpath
     * @return the session
     */
    public static LiquibaseSession open(Connection connection, LiquibaseUpgrade.TrackingSettings tracking,
                                        String masterResource) {
        return open(connection, tracking, masterResource, new ClassLoaderResourceAccessor());
    }

    /**
     * Opens a session for a changelog held by {@code accessor}.
     *
     * @param connection     the owner connection
     * @param tracking       the Liquibase tracking settings
     * @param masterResource the changelog master resource, relative to
     *                       {@code accessor}
     * @param accessor       the changelog accessor
     * @return the session
     */
    public static LiquibaseSession open(Connection connection, LiquibaseUpgrade.TrackingSettings tracking,
                                        String masterResource, ResourceAccessor accessor) {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(tracking, "tracking");
        Objects.requireNonNull(masterResource, "masterResource");
        Objects.requireNonNull(accessor, "accessor");
        try {
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(PostgresTestBase.closeIgnoring(connection)));
            database.setLiquibaseSchemaName(tracking.liquibaseSchema());
            database.setDatabaseChangeLogTableName(tracking.changeLogTable());
            database.setDatabaseChangeLogLockTableName(tracking.changeLogLockTable());
            return new LiquibaseSession(database, new Liquibase(masterResource, accessor, database));
        } catch (LiquibaseException e) {
            throw new IllegalStateException("could not open " + masterResource + ": " + e.getMessage(), e);
        }
    }

    /**
     * The changesets that would run on the next update, in changelog order. A run
     * of an already-applied changelog returns an empty list; a {@code runAlways}
     * changeset is always present.
     *
     * @return the pending changeset ids
     */
    public List<String> unrunChangeSets() {
        try {
            return liquibase.listUnrunChangeSets(new Contexts(), new LabelExpression()).stream()
                    .map(changeSet -> changeSet.getId())
                    .toList();
        } catch (LiquibaseException e) {
            throw new IllegalStateException("could not list unrun changesets: " + e.getMessage(), e);
        }
    }

    /**
     * Applies the changelog, returning the changesets that ran.
     *
     * @return the applied changeset ids, in changelog order
     */
    public List<String> apply() {
        List<String> pending = unrunChangeSets();
        try {
            liquibase.update(new Contexts());
        } catch (LiquibaseException e) {
            throw new IllegalStateException("could not apply the changelog: " + e.getMessage(), e);
        }
        return pending;
    }

    /**
     * Applies the next pending changeset, returning its id. This is the
     * changeset-at-a-time counterpart to {@link #apply()}, used by contracts
     * that compare the catalog before and after each changeset.
     *
     * @return the applied changeset id, or an empty list when nothing was
     *         applied
     */
    public List<String> applyOne() {
        List<String> pendingBefore = unrunChangeSets();
        try {
            liquibase.update(1, new Contexts(), new LabelExpression());
        } catch (LiquibaseException e) {
            throw new IllegalStateException("could not apply the next changeset: " + e.getMessage(), e);
        }
        List<String> pendingAfter = unrunChangeSets();
        List<String> applied = new ArrayList<>(pendingBefore);
        applied.removeAll(pendingAfter);
        return List.copyOf(applied);
    }

    /**
     * Makes every applied {@code runOnChange} changeset in this changelog look
     * changed, so the next {@link #apply()} re-executes it exactly as an edited
     * {@code runOnChange} changeset would. Each affected tracking row gets a
     * checksum that cannot match its content; a normal changeset's checksum is
     * left alone. The returned ids are the changesets that will re-run.
     *
     * @return the {@code runOnChange} changeset ids forced to re-execute
     */
    public List<String> forceRunOnChangeReexecution() {
        List<String> forced = new ArrayList<>();
        try {
            List<ChangeSet> runOnChange = liquibase.getDatabaseChangeLog().getChangeSets().stream()
                    .filter(ChangeSet::isRunOnChange)
                    .toList();
            CheckSum different = CheckSum.compute("lv-875.17 force runOnChange re-execution");
            String table = quote(database.getLiquibaseSchemaName()) + "."
                    + quote(database.getDatabaseChangeLogTableName());
            try (PreparedStatement statement = ((JdbcConnection) database.getConnection())
                    .getWrappedConnection().prepareStatement("UPDATE " + table
                            + " SET md5sum = ? WHERE id = ? AND author = ? AND filename = ?")) {
                for (ChangeSet changeSet : runOnChange) {
                    statement.setString(1, different.toString());
                    statement.setString(2, changeSet.getId());
                    statement.setString(3, changeSet.getAuthor());
                    statement.setString(4, changeSet.getFilePath());
                    int updated = statement.executeUpdate();
                    if (updated != 1) {
                        throw new IllegalStateException("expected one tracking row for changeset "
                                + changeSet.getId() + " in " + changeSet.getFilePath() + ", updated " + updated);
                    }
                    forced.add(changeSet.getId());
                }
            }
        } catch (LiquibaseException | SQLException e) {
            throw new IllegalStateException("could not force runOnChange re-execution: " + e.getMessage(), e);
        }
        return List.copyOf(forced);
    }

    /**
     * Rolls back the most recently applied changeset, returning its id. This is
     * the changeset-at-a-time counterpart to {@link #rollbackAll()}.
     *
     * @return the rolled-back changeset id, or an empty list when nothing was
     *         rolled back
     */
    public List<String> rollbackOne() {
        List<String> pendingBefore = unrunChangeSets();
        try {
            liquibase.rollback(1, new Contexts(), new LabelExpression());
        } catch (LiquibaseException e) {
            throw new IllegalStateException("could not roll back the last changeset: " + e.getMessage(), e);
        }
        List<String> pendingAfter = unrunChangeSets();
        List<String> rolledBack = new ArrayList<>(pendingAfter);
        rolledBack.removeAll(pendingBefore);
        Collections.reverse(rolledBack);
        return List.copyOf(rolledBack);
    }

    /**
     * Rolls back every applied changeset in reverse execution order, returning
     * the ids that were undone.
     *
     * @return the rolled-back changeset ids, in reverse execution order
     */
    public List<String> rollbackAll() {
        List<String> before = unrunChangeSets();
        try {
            liquibase.rollback(Integer.MAX_VALUE, new Contexts(), new LabelExpression());
        } catch (LiquibaseException e) {
            throw new IllegalStateException("could not roll back the changelog: " + e.getMessage(), e);
        }
        List<String> rolledBack = new ArrayList<>(unrunChangeSets());
        for (String id : before) {
            rolledBack.remove(id);
        }
        Collections.reverse(rolledBack);
        return List.copyOf(rolledBack);
    }

    private static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    @Override
    public void close() {
        try {
            database.close();
        } catch (LiquibaseException e) {
            throw new IllegalStateException("could not close the Liquibase session: " + e.getMessage(), e);
        }
    }
}
