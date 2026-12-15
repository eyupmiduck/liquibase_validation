package io.github.eyupmiduck.changelogvalidator.testing;

import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Base class for tests that need a migrated PostgreSQL database.
 *
 * <p>One PostgreSQL container is shared per image, and one template database is
 * prepared per distinct {@link Configuration configuration} (database, roles,
 * master and fixture changelogs, tracking tables and extension hook) and image,
 * connecting as the owner role like a real deployment. A later class whose
 * configuration differs but whose database name is the same therefore gets its
 * own template instead of silently cloning the first class's migrated schema.
 * Each test class then gets its own private database, created cheaply with
 * {@code CREATE DATABASE ... TEMPLATE ...}, and connects to it as the test role.
 * The private database is dropped after the class finishes.
 *
 * <p>A subclass supplies the project-specific values by overriding
 * {@link #projectProfile()} with one constant: it carries the
 * database/role/image/changelog {@link Configuration configuration}, the
 * managed and routine schemas, the caller role and the rollback directories.
 * {@link #configuration()} and the schema/role convenience accessors derive
 * from that profile. A one-off test may still override {@link #configuration()}
 * or an individual accessor. The shared helpers assume the test role is a member
 * of the caller role and has {@code CREATE} on the public schema, which the init
 * script must arrange.
 *
 * <p>The consumers must have JUnit, Testcontainers ({@code postgresql}), jOOQ,
 * {@code liquibase-core} and the PostgreSQL driver on the test classpath; a
 * {@code tests} classifier dependency is not transitive, so each consumer
 * declares them itself.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class PostgresTestBase {

    /**
     * The schema tests create their own tables in; the test role has
     * {@code CREATE} on it.
     */
    public static final String PUBLIC_SCHEMA = "public";

    /**
     * The schema Liquibase keeps its tracking tables in, so they stay out of the
     * application schemas. The custom image's init script creates it for real
     * databases; {@link #prepareTemplateDatabase} creates it for the template.
     */
    public static final String LIQUIBASE_SCHEMA = "liquibase";

    /**
     * The system property naming the PostgreSQL image the tests run against,
     * set by surefire and by the CI workflow matrix.
     */
    public static final String POSTGRES_IMAGE_PROPERTY = "postgres.image";

    /**
     * The PostgreSQL image the tests run against when the property is unset.
     */
    public static final String DEFAULT_POSTGRES_IMAGE = "postgres:17-alpine";

    /**
     * The one container per image, shared by every test class in the JVM.
     */
    private static final Map<String, PostgreSQLContainer> CONTAINERS = new ConcurrentHashMap<>();

    /**
     * The prepared template database per configuration/image fingerprint.
     */
    private static final Map<String, String> TEMPLATES = new ConcurrentHashMap<>();
    /**
     * jOOQ context connected to this test class's private database.
     */
    protected DSLContext dsl;
    /**
     * This test class's container, selected by its image.
     */
    private PostgreSQLContainer postgres;
    private String testDatabaseName;
    private Connection connection;

    private static void execute(Connection connection, String sql) throws SQLException {
        try (connection) {
            executeStatement(connection, sql);
        }
    }

    /**
     * Executes one statement on an existing connection without closing it.
     *
     * @param connection the connection
     * @param sql        the statement
     * @throws SQLException if the statement fails
     */
    protected static void executeStatement(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * Quotes a PostgreSQL identifier, doubling embedded quotes, so a database or
     * role name that needs quoting is used literally in administrative SQL.
     */
    protected static String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /**
     * Quotes every part of a dotted SQL name separately, so a qualified name is
     * rendered as {@code "schema"."object"}.
     *
     * @param identifier the identifier or dotted name
     * @return the quoted identifier
     */
    protected static String quoteQualifiedIdentifier(String identifier) {
        StringBuilder result = new StringBuilder();
        for (String part : identifier.split("\\.")) {
            if (!result.isEmpty()) {
                result.append('.');
            }
            result.append(quoteIdentifier(part));
        }
        return result.toString();
    }

    /**
     * Switches the connection to a role, for a test that exercises a caller
     * role's privileges. The role name is quoted because {@code SET ROLE} takes
     * no bind parameter.
     *
     * @param connection the connection
     * @param role       the role name
     * @throws SQLException if the role cannot be set
     */
    protected static void setRole(Connection connection, String role) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET ROLE " + quoteIdentifier(role));
        }
    }

    /**
     * Returns the schema name of a generated jOOQ table.
     *
     * @param table the table
     * @return the table's schema name
     */
    protected static String schema(Table<?> table) {
        return table.getSchema().getName();
    }

    /**
     * Returns the name of a generated jOOQ table.
     *
     * @param table the table
     * @return the table's name
     */
    protected static String name(Table<?> table) {
        return table.getName();
    }

    /**
     * Returns the current backend's PID.
     *
     * @param connection the connection
     * @return the backend PID
     * @throws SQLException if the query fails
     */
    protected static int backendPid(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT pg_backend_pid()")) {
            assertTrue(rows.next(), "pg_backend_pid() returns a row");
            return rows.getInt(1);
        }
    }

    /**
     * Sets the session's {@code statement_timeout}, so a blocked statement in a
     * concurrency test aborts instead of hanging the build.
     *
     * @param connection the connection
     * @param timeout    the timeout, for example {@code 15s}
     * @throws SQLException if the setting fails
     */
    protected static void setStatementTimeout(Connection connection, String timeout) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET statement_timeout = '" + timeout + "'");
        }
    }

    /**
     * Returns the SQLSTATE of the first {@link SQLException} in a throwable's
     * cause chain, or {@code null} when there is none.
     *
     * @param throwable the throwable to inspect
     * @return the SQLSTATE, or {@code null}
     */
    public static String sqlState(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException) {
                return sqlException.getSQLState();
            }
        }
        return null;
    }

    /**
     * Asserts that a call fails with the given SQLSTATE.
     *
     * @param expectedSqlState the expected SQLSTATE
     * @param call             the call under test
     */
    public static void assertSqlState(String expectedSqlState, Executable call) {
        DataAccessException exception = assertThrows(DataAccessException.class, call);
        assertEquals(expectedSqlState, sqlState(exception),
                () -> "expected SQLSTATE " + expectedSqlState + " but was: " + exception.getMessage());
    }

    /**
     * Asserts that a call fails with SQLSTATE {@code 23514}
     * ({@code check_violation}), as a domain constraint violation does.
     *
     * @param call the call under test
     */
    public static void assertDomainViolation(Executable call) {
        assertSqlState("23514", call);
    }

    /**
     * A fingerprint of everything that determines a template's contents. The
     * extension hook is compared by identity because its behavior cannot be
     * inspected; a consumer declares its configuration once, as a constant.
     */
    private static String templateKey(Configuration configuration, String image) {
        return image + "|" + configuration.databaseName() + "|" + configuration.ownerUser()
                + "|" + configuration.testUser() + "|" + configuration.masterResource()
                + "|" + configuration.databaseChangeLogTable()
                + "|" + configuration.databaseChangeLogLockTable()
                + "|" + configuration.fixturesResource()
                + "|" + System.identityHashCode(configuration.extensionInstaller());
    }

    private static String templateDatabaseName(Configuration configuration, String image) {
        String hash = UUID.nameUUIDFromBytes(templateKey(configuration, image)
                .getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        String name = configuration.databaseName() + "_tpl_" + hash.substring(0, 24);
        if (name.length() <= 63) {
            return name;
        }
        return "tpl_" + hash;
    }

    /**
     * Returns the {@code pg_locks.mode} spelling of a lock mode written the way
     * {@code LOCK TABLE} expects it, for example {@code ACCESS SHARE} to
     * {@code AccessShareLock}.
     *
     * @param mode the lock mode as written in SQL
     * @return the lock mode as reported by {@code pg_locks}
     */
    private static String lockModeName(String mode) {
        StringBuilder name = new StringBuilder();
        for (String word : mode.trim().split("\\s+")) {
            name.append(Character.toUpperCase(word.charAt(0)))
                    .append(word.substring(1).toLowerCase());
        }
        return name.append("Lock").toString();
    }

    /**
     * Wraps a connection so {@link Connection#close()} does nothing. Used where a
     * library (Liquibase) would otherwise close a connection the caller still
     * owns.
     *
     * @param delegate the real connection
     * @return a view of the connection whose {@code close()} is a no-op
     */
    protected static Connection closeIgnoring(Connection delegate) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        return null;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException error) {
                        throw error.getCause();
                    }
                });
    }

    /**
     * Stops a container whose startup or template preparation failed, attaching a
     * stop failure as suppressed. Package-private so the reset contract can be
     * tested without a real container.
     *
     * @param failed  the container to stop, or {@code null}
     * @param failure the startup failure
     */
    static void resetContainerAfterFailure(Runnable stop, Exception failure) {
        if (stop != null) {
            try {
                stop.run();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
        }
    }

    /**
     * Returns a stable, 128-bit name-derived suffix for a test or scratch
     * database name. The suffix is 32 lower-case hex characters, so the full
     * identifier stays under PostgreSQL's 63-byte limit for the prefixes used by
     * the test support.
     *
     * @param type the test class
     * @return the database-name suffix
     */
    protected static String databaseNameSuffix(Class<?> type) {
        return UUID.nameUUIDFromBytes(type.getName().getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "");
    }

    /**
     * Evaluates a SQL expression and returns its scalar value.
     *
     * @param expression the SQL expression
     * @param type       the expected Java type
     * @param <T>        the expected Java type
     * @return the expression's value, never null
     */
    protected <T> T evaluate(String expression, Class<T> type) {
        Record record = dsl.fetchOne("SELECT " + expression);
        assertNotNull(record, () -> "no row returned for expression: " + expression);
        T value = record.get(0, type);
        assertNotNull(value, () -> "NULL returned for expression: " + expression);
        return value;
    }

    /**
     * Returns the name of the database this test's jOOQ context is connected to.
     *
     * @return the current database name
     */
    protected String currentDatabase() {
        return dsl.fetchValue(DSL.currentCatalog());
    }

    /**
     * Returns the OID of a relation, resolving the name with PostgreSQL's own
     * {@code regclass} rules.
     *
     * @param qualifiedName the schema-qualified relation name
     * @return the relation OID
     */
    protected long relationOid(String qualifiedName) {
        return dsl.fetchOne("SELECT ?::regclass::oid", qualifiedName).get(0, Long.class);
    }

    /**
     * Cancels another backend, for concurrency tests that stop a worker or a
     * competing session.
     *
     * @param pid the backend PID
     * @return whether the signal was sent
     */
    protected boolean cancelBackend(int pid) {
        return Boolean.TRUE.equals(dsl.fetchValue(DSL.function(
                DSL.name("pg_catalog", "pg_cancel_backend"), SQLDataType.BOOLEAN,
                DSL.val(pid))));
    }

    /**
     * Opens an additional test-role connection with a server-side statement
     * timeout, for a worker in a concurrency test. The caller closes it.
     *
     * @param timeout the timeout, for example {@code 15s}
     * @return the connection
     * @throws SQLException if the connection or the setting fails
     */
    protected Connection openConnectionWithStatementTimeout(String timeout) throws SQLException {
        Connection connection = openTestConnection();
        try {
            setStatementTimeout(connection, timeout);
            return connection;
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
    }

    /**
     * Executes one statement on a superuser connection to this test's database.
     *
     * @param sql the statement
     * @throws SQLException if the statement fails
     */
    protected void executeAsSuperuser(String sql) throws SQLException {
        try (Connection admin = openAdminConnection(currentDatabase())) {
            executeStatement(admin, sql);
        }
    }

    /**
     * The project values shared by this base and every contract: the container
     * and changelog configuration, the managed, application and routine schemas,
     * the caller role, the rollback directories and the changelog resource
     * locations.
     *
     * <p>Override this once with a constant. A consumer's regular test base and
     * every contract subclass then read the same values, so they cannot drift.
     *
     * @return the project profile
     */
    protected ProjectProfile projectProfile() {
        return ProjectProfile.DEFAULT;
    }

    /**
     * The container and changelog configuration, derived from
     * {@link #projectProfile()} so the profile is the single source of truth.
     *
     * @return the configuration
     */
    protected Configuration configuration() {
        return projectProfile().configuration();
    }

    /**
     * The Liquibase tracking settings, derived from the profile's configuration
     * so a contract and the regular test base cannot drift.
     *
     * @return the tracking settings
     */
    protected LiquibaseUpgrade.TrackingSettings trackingSettings() {
        Configuration configuration = configuration();
        return new LiquibaseUpgrade.TrackingSettings(
                LIQUIBASE_SCHEMA, configuration.databaseChangeLogTable(),
                configuration.databaseChangeLogLockTable());
    }

    /**
     * The PostgreSQL image to run, matching the one used for jOOQ codegen: the
     * {@value #POSTGRES_IMAGE_PROPERTY} system property when set (surefire and
     * the CI matrix set it), otherwise the configured image.
     */
    protected String postgresImage() {
        return System.getProperty(POSTGRES_IMAGE_PROPERTY, configuration().postgresImage());
    }

    /**
     * The application schemas the changelog manages.
     *
     * @return the managed schemas
     */
    protected Collection<String> managedSchemas() {
        return projectProfile().managedSchemas();
    }

    /**
     * The schemas that must not hold Liquibase's generic tracking-table names.
     *
     * @return the application schemas
     */
    protected Collection<String> applicationSchemas() {
        return projectProfile().applicationSchemas();
    }

    /**
     * The schemas whose functions and procedures the routine contracts inspect.
     *
     * @return the routine schemas
     */
    protected Collection<String> routineSchemas() {
        return projectProfile().routineSchemas();
    }

    /**
     * The application role the grant changeset targets, or {@code null}.
     *
     * @return the caller role, or {@code null}
     */
    protected String callerRole() {
        return projectProfile().callerRole();
    }

    /**
     * The classpath directories holding routine rollback SQL.
     *
     * @return the rollback directories
     */
    protected Collection<String> routineRollbackDirectories() {
        return projectProfile().routineRollbackDirectories();
    }

    /**
     * The classpath directories holding trigger rollback SQL.
     *
     * @return the rollback directories
     */
    protected Collection<String> triggerRollbackDirectories() {
        return projectProfile().triggerRollbackDirectories();
    }

    /**
     * Installs extensions and grants in a database before the changelog runs
     * (for example {@code plpgsql_check} or {@code pg_background}). The default
     * runs the configured {@link Configuration.ExtensionInstaller}, so a project
     * that shares one configuration also shares its extension setup; a subclass
     * may override this method instead.
     *
     * @param templateDatabase the database name
     * @throws SQLException if the bootstrap fails
     */
    protected void installExtensions(String templateDatabase) throws SQLException {
        Configuration.ExtensionInstaller installer = configuration().extensionInstaller();
        if (installer == null) {
            return;
        }
        try (Connection admin = adminConnection(templateDatabase)) {
            installer.install(admin);
        }
    }

    /**
     * Selects this class's image container, prepares its configuration's
     * template once per JVM, and creates this class's private database from it.
     */
    @BeforeAll
    void startContainerAndCreateTestDatabase() throws Exception {
        Configuration configuration = configuration();
        String image = postgresImage();
        String template = templateDatabaseName(configuration, image);
        String key = templateKey(configuration, image);
        synchronized (PostgresTestBase.class) {
            postgres = CONTAINERS.get(image);
            boolean created = false;
            if (postgres == null) {
                postgres = new PostgreSQLContainer(DockerImageName.parse(image)
                        .asCompatibleSubstituteFor("postgres"))
                        .withDatabaseName(configuration.databaseName());
                try {
                    postgres.start();
                    CONTAINERS.put(image, postgres);
                    created = true;
                } catch (Exception e) {
                    // Leave no half-initialized static state: a started container
                    // without a prepared template would make every later class
                    // skip preparation and fail with a misleading error.
                    var failed = postgres;
                    postgres = null;
                    resetContainerAfterFailure(failed == null ? null : failed::stop, e);
                    throw new IllegalStateException("Failed to start the PostgreSQL test container", e);
                }
            }
            ensureDatabase(configuration.databaseName());
            if (!TEMPLATES.containsKey(key)) {
                try {
                    prepareTemplateDatabase(configuration, template);
                    TEMPLATES.put(key, template);
                } catch (Exception e) {
                    if (created) {
                        CONTAINERS.remove(image);
                        var failed = postgres;
                        postgres = null;
                        resetContainerAfterFailure(failed::stop, e);
                    }
                    throw new IllegalStateException("Failed to prepare the template database for "
                            + configuration.masterResource(), e);
                }
            }
        }
        createTestDatabase(configuration, template);
    }

    /**
     * Creates the configuration database in a container started by another
     * configuration with a different database name. The superuser's maintenance
     * database always exists.
     */
    private void ensureDatabase(String database) throws SQLException {
        try (Connection admin = connection(postgres.getDatabaseName(), postgres.getUsername(),
                postgres.getPassword());
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + quoteIdentifier(database));
        } catch (SQLException e) {
            if (!"42P04".equals(e.getSQLState())) {
                throw e;
            }
        }
    }

    private void prepareTemplateDatabase(Configuration configuration, String template) {
        String database = configuration.databaseName();
        try {
            // Tolerate a template left behind by an interrupted earlier run in
            // the same container, so setup is repeatable.
            execute(adminConnection(database),
                    "DROP DATABASE IF EXISTS " + quoteIdentifier(template) + " WITH (FORCE)");
            execute(adminConnection(database), "CREATE DATABASE " + quoteIdentifier(template));
            // The template is fresh, so grant the owner role the privileges it
            // needs to run Liquibase (as the init script does for the main
            // database): CREATE on the database and on its public schema. The
            // test role may create tables it owns in public too.
            execute(adminConnection(database),
                    "GRANT CREATE ON DATABASE " + quoteIdentifier(template) + " TO "
                            + quoteIdentifier(configuration.ownerUser()));
            try (Connection admin = adminConnection(template);
                 Statement statement = admin.createStatement()) {
                statement.execute("GRANT CREATE ON SCHEMA public TO "
                        + quoteIdentifier(configuration.ownerUser()));
                statement.execute("GRANT CREATE ON SCHEMA public TO "
                        + quoteIdentifier(configuration.testUser()));
            }
            installExtensions(template);
            try (Connection owner = connection(template, configuration.ownerUser(),
                    configuration.ownerPassword())) {
                try (Statement statement = owner.createStatement()) {
                    statement.execute("CREATE SCHEMA IF NOT EXISTS " + LIQUIBASE_SCHEMA);
                }
                Database liquibaseDatabase = DatabaseFactory.getInstance()
                        .findCorrectDatabaseImplementation(new JdbcConnection(owner));
                liquibaseDatabase.setLiquibaseSchemaName(LIQUIBASE_SCHEMA);
                liquibaseDatabase.setDatabaseChangeLogTableName(configuration.databaseChangeLogTable());
                liquibaseDatabase.setDatabaseChangeLogLockTableName(configuration.databaseChangeLogLockTable());
                new Liquibase(configuration.masterResource(), new ClassLoaderResourceAccessor(), liquibaseDatabase)
                        .update();
                String fixtures = configuration.fixturesResource();
                if (fixtures != null) {
                    new Liquibase(fixtures, new ClassLoaderResourceAccessor(), liquibaseDatabase).update();
                }
            }
            // Mark as a real template and forbid connections, so a leaked session
            // cannot make CREATE DATABASE ... TEMPLATE fail.
            execute(adminConnection(database),
                    "ALTER DATABASE " + quoteIdentifier(template)
                            + " WITH IS_TEMPLATE TRUE ALLOW_CONNECTIONS FALSE");
        } catch (Exception e) {
            throw new IllegalStateException("Failed to prepare template database", e);
        }
    }

    private void createTestDatabase(Configuration configuration, String template) throws SQLException {
        // Bounded and collision-resistant: a 128-bit name-derived suffix keeps
        // the identifier under PostgreSQL's 63-byte limit and makes a collision
        // across a large suite negligible. Quoted so an unusual class name
        // cannot produce an invalid identifier.
        String suffix = databaseNameSuffix(getClass());
        testDatabaseName = "test_" + suffix;
        try (Connection admin = adminConnection(configuration.databaseName());
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + quoteIdentifier(testDatabaseName)
                    + " TEMPLATE " + quoteIdentifier(template));
        } catch (SQLException e) {
            dropDatabaseQuietly();
            throw e;
        }
        try {
            connection = connection(testDatabaseName, configuration.testUser(), configuration.testPassword());
            dsl = DSL.using(connection, SQLDialect.POSTGRES);
        } catch (SQLException e) {
            if (connection != null) {
                connection.close();
            }
            dropDatabaseQuietly();
            throw e;
        }
    }

    private Connection adminConnection(String database) throws SQLException {
        return connection(database, postgres.getUsername(), postgres.getPassword());
    }

    /**
     * Opens a superuser connection to a database in the shared container, for
     * use from {@link #installExtensions(String)}. The caller closes it.
     *
     * @param database the database to connect to
     * @return a superuser connection
     * @throws SQLException if the connection cannot be opened
     */
    protected Connection openAdminConnection(String database) throws SQLException {
        return adminConnection(database);
    }

    private Connection connection(String database, String user, String password) throws SQLException {
        return DriverManager.getConnection(
                "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/" + database,
                user, password);
    }

    /**
     * Opens an additional connection to this test class's private database as
     * the test role, for tests that need a second session. The caller is
     * responsible for closing it.
     *
     * @return a new connection to the private test database
     * @throws SQLException if the connection cannot be opened
     */
    protected Connection openTestConnection() throws SQLException {
        Configuration configuration = configuration();
        return connection(testDatabaseName, configuration.testUser(), configuration.testPassword());
    }

    /**
     * Opens a connection to this test class's private database as the schema
     * owner, for tests that must change data the caller role cannot. The caller
     * is responsible for closing it.
     *
     * @return a new owner connection to the private test database
     * @throws SQLException if the connection cannot be opened
     */
    protected Connection openOwnerConnection() throws SQLException {
        Configuration configuration = configuration();
        return connection(testDatabaseName, configuration.ownerUser(), configuration.ownerPassword());
    }

    /**
     * Opens a connection to an arbitrary database in the shared container as
     * the test role, for a test that builds its own database (for example the
     * previous-release upgrade test). The caller is responsible for closing it.
     *
     * @param database the database to connect to
     * @return a new connection as the test role
     * @throws SQLException if the connection cannot be opened
     */
    protected Connection openTestConnection(String database) throws SQLException {
        Configuration configuration = configuration();
        return connection(database, configuration.testUser(), configuration.testPassword());
    }

    /**
     * Opens a connection to an arbitrary database in the shared container as
     * the schema owner, for a test that builds its own database. The caller is
     * responsible for closing it.
     *
     * @param database the database to connect to
     * @return a new owner connection
     * @throws SQLException if the connection cannot be opened
     */
    protected Connection openOwnerConnection(String database) throws SQLException {
        Configuration configuration = configuration();
        return connection(database, configuration.ownerUser(), configuration.ownerPassword());
    }

    /**
     * Creates a scratch database, replacing one left behind by an interrupted
     * earlier run. Unlike {@link #createDatabase(String)}, this is safe to call
     * after a crash: the stale database is dropped with {@code IF EXISTS ...
     * WITH (FORCE)} before the new one is created.
     *
     * @param database the database to create
     * @throws SQLException if the stale database cannot be dropped or the new one
     *                      cannot be created
     */
    protected void createScratchDatabase(String database) throws SQLException {
        dropDatabase(database);
        createDatabase(database);
    }

    /**
     * Creates an empty database in the shared container, as the superuser. The
     * caller grants the owner role the privileges it needs and drops the
     * database afterwards.
     *
     * @param database the database to create
     * @throws SQLException if the database cannot be created
     */
    protected void createDatabase(String database) throws SQLException {
        execute(adminConnection(configuration().databaseName()), "CREATE DATABASE " + quoteIdentifier(database));
    }

    /**
     * Drops a database in the shared container, as the superuser, tolerating an
     * already-gone database.
     *
     * @param database the database to drop
     * @throws SQLException if the database cannot be dropped
     */
    protected void dropDatabase(String database) throws SQLException {
        execute(adminConnection(configuration().databaseName()),
                "DROP DATABASE IF EXISTS " + quoteIdentifier(database) + " WITH (FORCE)");
    }

    /**
     * Prepares a freshly-created scratch database for a Liquibase run as the
     * owner: installs the project's extensions, grants the owner and test roles
     * the privileges a real deployment has, and creates the tracking schema. The
     * shared template and the upgrade/round-trip scratch databases all use this,
     * so their setup cannot drift.
     *
     * @param database        the scratch database
     * @param liquibaseSchema the schema to hold the tracking tables
     * @throws SQLException if the preparation fails
     */
    protected void prepareScratchDatabase(String database, String liquibaseSchema) throws SQLException {
        Configuration configuration = configuration();
        // The scratch database is fresh, so the project's extension hook (for
        // example plpgsql_check or pg_background, which the changelog's routines
        // reference) must run here too.
        installExtensions(database);
        // The owner creates the changelog's schemas and objects, so grant it what
        // a real deployment would have (the init script does this for the
        // project's main database only).
        try (Connection admin = adminConnection(configuration.databaseName());
             Statement statement = admin.createStatement()) {
            statement.execute("GRANT CREATE ON DATABASE " + quoteIdentifier(database)
                    + " TO " + quoteIdentifier(configuration.ownerUser()));
        }
        try (Connection admin = adminConnection(database);
             Statement statement = admin.createStatement()) {
            statement.execute("GRANT CREATE ON SCHEMA public TO " + quoteIdentifier(configuration.ownerUser()));
            statement.execute("GRANT CREATE ON SCHEMA public TO " + quoteIdentifier(configuration.testUser()));
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + quoteIdentifier(liquibaseSchema)
                    + " AUTHORIZATION " + quoteIdentifier(configuration.ownerUser()));
        }
    }

    /**
     * Returns whether a base table exists (ordinary or partitioned), reading the
     * catalog directly so the lookup works for schemas the test role has no
     * privileges on. A view, sequence or index with the same name does not count.
     *
     * @param schema   the schema name
     * @param relation the table name
     * @return {@code true} when the table exists
     */
    protected boolean relationExists(String schema, String relation) {
        return Boolean.TRUE.equals(dsl.fetchValue(
                """
                        SELECT EXISTS (
                            SELECT 1
                            FROM pg_class c
                            JOIN pg_namespace n ON n.oid = c.relnamespace
                            WHERE n.nspname = ? AND c.relname = ?
                              AND c.relkind IN ('r', 'p')
                        )
                        """,
                schema, relation));
    }

    /**
     * Returns whether a table exists.
     *
     * @param schema the table schema
     * @param table  the table name
     * @return {@code true} when the table exists
     */
    protected boolean tableExists(String schema, String table) {
        return relationExists(schema, table);
    }

    /**
     * Returns whether a table exists in the public schema.
     *
     * @param table the table name
     * @return {@code true} when the table exists
     */
    protected boolean tableExists(String table) {
        return tableExists(PUBLIC_SCHEMA, table);
    }

    /**
     * Returns the {@code information_schema.columns} row for a column, or
     * {@code null} when the column does not exist.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return the column's information_schema row, or {@code null}
     */
    protected Record column(String schema, String table, String column) {
        return dsl.fetchOne(
                """
                        SELECT *
                        FROM information_schema.columns
                        WHERE table_schema = ? AND table_name = ? AND column_name = ?
                        """,
                schema, table, column);
    }

    /**
     * Returns whether a column exists.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return {@code true} when the column exists
     */
    protected boolean hasColumn(String schema, String table, String column) {
        return column(schema, table, column) != null;
    }

    /**
     * Returns a single {@code information_schema.columns} attribute for a
     * column, failing when the column does not exist.
     *
     * @param schema    the table schema
     * @param table     the table name
     * @param column    the column name
     * @param attribute the information_schema column to read
     * @return the attribute value
     */
    protected String columnAttribute(String schema, String table, String column, String attribute) {
        Record record = column(schema, table, column);
        assertNotNull(record, () -> "column not found: " + schema + "." + table + "." + column);
        return record.get(attribute, String.class);
    }

    /**
     * Returns whether the named trigger exists on a table.
     *
     * @param schema  the table schema
     * @param table   the table name
     * @param trigger the trigger name
     * @return {@code true} when the trigger exists
     */
    protected boolean triggerExists(String schema, String table, String trigger) {
        return Boolean.TRUE.equals(dsl.fetchValue(
                """
                        SELECT EXISTS (
                            SELECT 1
                            FROM pg_trigger t
                            JOIN pg_class c ON c.oid = t.tgrelid
                            JOIN pg_namespace n ON n.oid = c.relnamespace
                            WHERE n.nspname = ? AND c.relname = ? AND t.tgname = ? AND NOT t.tgisinternal
                        )
                        """,
                schema, table, trigger));
    }

    /**
     * Holds an ACCESS SHARE lock on a table on a second connection, which
     * conflicts with the ACCESS EXCLUSIVE lock an {@code ALTER TABLE} needs.
     * The caller owns the connection and must close it to release the lock.
     *
     * @param connection a connection to this test class's private database
     * @param table      the table to lock
     * @return the backend PID holding the lock
     * @throws SQLException if the lock cannot be taken
     */
    protected int holdAccessShareLock(Connection connection, String table) throws SQLException {
        return holdTableLock(connection, table, "ACCESS SHARE");
    }

    /**
     * Holds a table lock in the given mode on a second connection, so a test
     * can make a routine wait for it. The caller owns the connection and must
     * close it to release the lock.
     *
     * @param connection a connection to this test class's private database
     * @param table      the table to lock
     * @param mode       the PostgreSQL lock mode, for example {@code ACCESS SHARE}
     * @return the backend PID holding the lock, so a wait can be scoped to this
     * exact session rather than any session holding the same lock
     * @throws SQLException if the lock cannot be taken
     */
    protected int holdTableLock(Connection connection, String table, String mode) throws SQLException {
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            statement.execute("LOCK TABLE " + table + " IN " + mode + " MODE");
        }
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT pg_backend_pid()")) {
            result.next();
            return result.getInt(1);
        }
    }

    /**
     * Waits until the given competing session holds an ACCESS SHARE lock on the
     * table, so a test can be sure its own blocker is in place before calling a
     * routine that must wait for it.
     *
     * @param table     the table to check
     * @param holderPid the backend PID expected to hold the lock
     * @throws InterruptedException if waiting for the lock is interrupted
     */
    protected void awaitAccessShareLockHeld(String table, int holderPid) throws InterruptedException {
        awaitTableLockHeld(table, "AccessShareLock", holderPid);
    }

    /**
     * Waits until the given competing session holds a lock in the given mode on
     * the table, so a test can be sure its own blocker is in place before
     * calling a routine that must wait for it. Scoping the lookup to the holder
     * PID prevents an unrelated session's lock from satisfying the wait.
     *
     * @param table     the table to check
     * @param mode      the PostgreSQL lock mode as reported by {@code pg_locks},
     *                  for example {@code AccessExclusiveLock}
     * @param holderPid the backend PID expected to hold the lock
     * @throws InterruptedException if waiting for the lock is interrupted
     */
    protected void awaitTableLockHeld(String table, String mode, int holderPid) throws InterruptedException {
        String schema = null;
        String relation = table;
        int dot = table.lastIndexOf('.');
        if (dot > 0) {
            schema = table.substring(0, dot);
            relation = table.substring(dot + 1);
        }
        for (int attempt = 0; attempt < 100; attempt++) {
            Object held = dsl.fetchValue(
                    """
                            SELECT EXISTS (
                                SELECT 1
                                FROM pg_locks l
                                JOIN pg_class c ON c.oid = l.relation
                                JOIN pg_namespace n ON n.oid = c.relnamespace
                                WHERE c.relname = ?
                                    AND n.nspname = COALESCE(CAST(? AS text), current_schema())
                                    AND l.mode = ?
                                    AND l.granted
                                    AND l.pid = ?
                            )
                            """,
                    relation, schema, mode, holderPid);
            if (Boolean.TRUE.equals(held)) {
                return;
            }
            Thread.sleep(50);
        }
        fail("the competing session did not acquire its " + mode + " lock on " + table);
    }

    /**
     * Rolls back a connection after a delay on a dedicated daemon thread, so a
     * test can release a held lock while the test thread is blocked in a call.
     * The returned future completes once the rollback has run, or fails with
     * the rollback error.
     *
     * @param connection  the connection to roll back
     * @param delayMillis how long to hold before rolling back
     * @return a future that completes when the rollback has run
     */
    protected CompletableFuture<Void> rollbackAfter(Connection connection, long delayMillis) {
        CompletableFuture<Void> completed = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(delayMillis);
                connection.rollback();
                completed.complete(null);
            } catch (Throwable e) {
                completed.completeExceptionally(e);
            }
        }, "lock-holder-rollback");
        thread.setDaemon(true);
        thread.start();
        return completed;
    }

    /**
     * Runs {@code call} while another session holds an ACCESS SHARE lock on
     * {@code table}, and asserts it gives up with SQLSTATE {@code 55P03} within
     * {@code maxMillis}. The settings passed to the call must make the budget
     * short, so the bound distinguishes giving up from retrying for seconds.
     *
     * @param table     the locked table
     * @param maxMillis the maximum expected time to give up
     * @param call      the call expected to fail
     * @throws SQLException         if the competing connection cannot be opened
     * @throws InterruptedException if waiting for the lock is interrupted
     */
    protected void assertGivesUpWhileTableLocked(String table, long maxMillis, Executable call)
            throws SQLException, InterruptedException {
        assertGivesUpWhileTableLocked(table, "ACCESS SHARE", maxMillis, call);
    }

    /**
     * Runs {@code call} while another session holds a lock in the given mode on
     * {@code table}, and asserts it gives up with SQLSTATE {@code 55P03} within
     * {@code maxMillis}. The settings passed to the call must make the budget
     * short, so the bound distinguishes giving up from retrying for seconds.
     * Use {@code ACCESS EXCLUSIVE} for routines whose final statement takes only
     * SHARE UPDATE EXCLUSIVE, which an ACCESS SHARE lock does not block.
     *
     * @param table     the locked table
     * @param mode      the PostgreSQL lock mode, for example {@code ACCESS SHARE}
     * @param maxMillis the maximum expected time to give up
     * @param call      the call expected to fail
     * @throws SQLException         if the competing connection cannot be opened
     * @throws InterruptedException if waiting for the lock is interrupted
     */
    protected void assertGivesUpWhileTableLocked(String table, String mode, long maxMillis, Executable call)
            throws SQLException, InterruptedException {
        try (Connection other = openTestConnection()) {
            int holderPid = holdTableLock(other, table, mode);
            awaitTableLockHeld(table, lockModeName(mode), holderPid);

            long startedAt = System.nanoTime();
            assertSqlState("55P03", call);
            long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;

            assertTrue(elapsedMillis < maxMillis,
                    () -> "the call did not give up within " + maxMillis + " ms; took " + elapsedMillis + " ms");
        }
    }

    /**
     * Runs {@code call} while another session holds an ACCESS SHARE lock on
     * {@code table}, releasing the lock after {@code releaseDelayMillis}.
     *
     * @param table              the locked table
     * @param releaseDelayMillis how long to hold the lock before releasing it
     * @param call               the call to run
     */
    protected void runWhileTableLocked(String table, long releaseDelayMillis, Runnable call) {
        try (Connection other = openTestConnection()) {
            int holderPid = holdAccessShareLock(other, table);
            awaitAccessShareLockHeld(table, holderPid);

            CompletableFuture<Void> release = rollbackAfter(other, releaseDelayMillis);
            Throwable failure = null;
            try {
                call.run();
            } catch (Throwable e) {
                failure = e;
                throw e;
            } finally {
                // Do not let a rollback failure hide the primary failure.
                try {
                    release.join();
                } catch (CompletionException e) {
                    if (failure != null) {
                        failure.addSuppressed(e);
                    } else {
                        throw e;
                    }
                }
            }
        } catch (SQLException | InterruptedException e) {
            throw new IllegalStateException("failed while running under a table lock", e);
        }
    }

    /**
     * Creates a table owned by the test role, so SECURITY INVOKER routines that
     * require ownership can operate on it.
     *
     * @param table   the table name
     * @param columns the column definitions, without the surrounding
     *                parentheses
     */
    protected void createTestTable(String table, String columns) {
        dsl.execute("CREATE TABLE " + table + " (" + columns + ")");
    }

    /**
     * Drops a table created by {@link #createTestTable}, if it exists.
     *
     * @param table the table name
     */
    protected void dropTestTable(String table) {
        dsl.execute("DROP TABLE IF EXISTS " + table);
    }

    /**
     * Returns a column's {@code pg_attribute} row, failing when the column does
     * not exist. Used for attributes that {@code information_schema.columns}
     * does not expose ({@code attidentity}, {@code attstorage},
     * {@code attcompression}, {@code attgenerated}).
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return the column's pg_attribute row
     */
    private Record pgAttribute(String schema, String table, String column) {
        Record record = dsl.fetchOne(
                """
                        SELECT a.attidentity::text AS attidentity,
                               a.attstorage::text AS attstorage,
                               a.attcompression::text AS attcompression,
                               (a.attgenerated <> '') AS attgenerated
                        FROM pg_attribute a
                        JOIN pg_class c ON c.oid = a.attrelid
                        JOIN pg_namespace n ON n.oid = c.relnamespace
                        WHERE n.nspname = ? AND c.relname = ? AND a.attname = ?
                        """,
                schema, table, column);
        assertNotNull(record, () -> "column not found: " + schema + "." + table + "." + column);
        return record;
    }

    /**
     * Returns a column's identity code: {@code 'a'} for ALWAYS, {@code 'd'} for
     * BY DEFAULT, {@code ''} for no identity.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return the identity code
     */
    protected String columnIdentity(String schema, String table, String column) {
        return pgAttribute(schema, table, column).get("attidentity", String.class);
    }

    /**
     * Returns a column's storage mode name ({@code plain}, {@code external},
     * {@code main} or {@code extended}).
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return the storage mode name
     */
    protected String columnStorage(String schema, String table, String column) {
        // attstorage is a single code: p=plain, e=external, m=main, x=extended.
        String code = pgAttribute(schema, table, column).get("attstorage", String.class);
        return switch (code) {
            case "p" -> "plain";
            case "e" -> "external";
            case "m" -> "main";
            case "x" -> "extended";
            default -> code;
        };
    }

    /**
     * Returns a column's compression method name ({@code pglz}, {@code lz4} or
     * {@code default}).
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return the compression method name
     */
    protected String columnCompression(String schema, String table, String column) {
        // attcompression is a single code: p=pglz, l=lz4, empty=default.
        String code = pgAttribute(schema, table, column).get("attcompression", String.class);
        return switch (code) {
            case "p" -> "pglz";
            case "l" -> "lz4";
            case "" -> "default";
            default -> code;
        };
    }

    /**
     * Returns whether a column is generated.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return {@code true} when the column is generated
     */
    protected boolean isGenerated(String schema, String table, String column) {
        return Boolean.TRUE.equals(pgAttribute(schema, table, column).get("attgenerated", Boolean.class));
    }

    /**
     * Returns whether the named constraint on a table is validated, failing when
     * no such constraint exists on that table. The lookup is scoped to the
     * {@code (schema, table, name)} triple because constraint names are only
     * unique per table.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param name   the constraint name
     * @return {@code true} when the constraint is validated
     */
    protected boolean constraintValidated(String schema, String table, String name) {
        Record record = dsl.fetchOne(
                """
                        SELECT convalidated
                        FROM pg_constraint
                        WHERE conname = ?
                            AND conrelid = (SELECT oid FROM pg_class WHERE relname = ?
                                              AND relnamespace = (SELECT oid FROM pg_namespace WHERE nspname = ?))
                        """,
                name, table, schema);
        assertNotNull(record, () -> "constraint not found: " + schema + "." + table + "." + name);
        return Boolean.TRUE.equals(record.get("convalidated", Boolean.class));
    }

    /**
     * Asserts that a column is nullable.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     */
    protected void assertNullable(String schema, String table, String column) {
        assertEquals("YES", columnAttribute(schema, table, column, "is_nullable"),
                () -> column + " should be nullable");
    }

    /**
     * Asserts that a column is not nullable.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     */
    protected void assertNotNullable(String schema, String table, String column) {
        assertEquals("NO", columnAttribute(schema, table, column, "is_nullable"),
                () -> column + " should not be nullable");
    }

    /**
     * Asserts that a column has a default expression containing the given text.
     *
     * @param schema            the table schema
     * @param table             the table name
     * @param column            the column name
     * @param expectedSubstring a substring the default expression must contain
     */
    protected void assertColumnDefault(String schema, String table, String column, String expectedSubstring) {
        String defaultExpression = columnAttribute(schema, table, column, "column_default");
        assertNotNull(defaultExpression, () -> column + " should have a default");
        assertTrue(defaultExpression.contains(expectedSubstring),
                () -> "default " + defaultExpression + " should contain " + expectedSubstring);
    }

    /**
     * Asserts that a column has no default expression.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     */
    protected void assertNoColumnDefault(String schema, String table, String column) {
        assertNull(columnAttribute(schema, table, column, "column_default"),
                () -> column + " should have no default");
    }

    /**
     * Asserts that the named constraint on a table is validated.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param name   the constraint name
     */
    protected void assertValidated(String schema, String table, String name) {
        assertTrue(constraintValidated(schema, table, name), () -> name + " should be validated");
    }

    /**
     * Asserts that the named constraint on a table is not validated.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param name   the constraint name
     */
    protected void assertNotValidated(String schema, String table, String name) {
        assertFalse(constraintValidated(schema, table, name), () -> name + " should not be validated");
    }

    /**
     * Returns whether the named constraint exists on a table.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param name   the constraint name
     * @return {@code true} when the constraint exists on that table
     */
    protected boolean constraintExists(String schema, String table, String name) {
        return Boolean.TRUE.equals(dsl.fetchValue(
                """
                        SELECT EXISTS (
                            SELECT 1 FROM pg_constraint
                            WHERE conname = ?
                                AND conrelid = (SELECT oid FROM pg_class WHERE relname = ?
                                                  AND relnamespace = (SELECT oid FROM pg_namespace WHERE nspname = ?))
                        )
                        """,
                name, table, schema));
    }

    /**
     * Returns whether any constraint with the given name exists in a schema.
     * Constraint names are unique per table, not per schema, so this matches a
     * name on any table in the schema.
     *
     * @param schema the schema name
     * @param name   the constraint name
     * @return {@code true} when a constraint with that name exists in the schema
     */
    protected boolean constraintExists(String schema, String name) {
        return Boolean.TRUE.equals(dsl.fetchValue(
                """
                        SELECT EXISTS (
                            SELECT 1 FROM pg_constraint
                            WHERE conname = ?
                                AND connamespace = (SELECT oid FROM pg_namespace WHERE nspname = ?)
                        )
                        """,
                name, schema));
    }

    /**
     * Returns the {@code contype} of the named constraint in a schema
     * ({@code p} primary key, {@code u} unique, {@code f} foreign key,
     * {@code c} check).
     *
     * @param schema the schema name
     * @param name   the constraint name
     * @return the constraint type code
     */
    protected String constraintType(String schema, String name) {
        Record record = dsl.fetchOne(
                """
                        SELECT contype::text FROM pg_constraint
                        WHERE conname = ? AND connamespace = (SELECT oid FROM pg_namespace WHERE nspname = ?)
                        """,
                name, schema);
        assertNotNull(record, () -> "constraint not found: " + schema + "." + name);
        return record.get(0, String.class);
    }

    /**
     * Drops this class's private database, ignoring an already-gone database, so
     * a failed setup does not leak it.
     */
    private void dropDatabaseQuietly() {
        if (testDatabaseName == null) {
            return;
        }
        try {
            dropDatabase(testDatabaseName);
        } catch (SQLException ignored) {
            // Best effort; the @AfterAll cleanup is the backstop.
        }
    }

    /**
     * Closes the connection and drops this test class's private database.
     */
    @AfterAll
    void closeAndDropTestDatabase() throws Exception {
        try {
            if (connection != null) {
                connection.close();
            }
        } finally {
            // Drop even if closing the connection failed, so the per-class
            // database cannot be leaked by a broken connection.
            dropDatabaseQuietly();
        }
    }

    /**
     * Returns whether the test class's private database is still open and
     * usable; used by tests that need to assert setup ran.
     *
     * @return {@code true} when the database connection is open
     */
    protected boolean databaseReady() {
        try {
            return connection != null && !connection.isClosed();
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * The container and changelog configuration of a consumer: the database and
     * role names, the PostgreSQL image, the changelog resources and the
     * Liquibase tracking-table names.
     *
     * <p>A consumer normally puts one constant of this type in its
     * {@link ProjectProfile} and returns that profile from
     * {@link #projectProfile()}; the regular test base and every contract then
     * share the value. A one-off test may still override
     * {@link #configuration()}.
     *
     * @param databaseName               the database the container is created
     *                                   with and the tests connect to
     * @param ownerUser                  the owner role, which runs Liquibase and
     *                                   owns the schema objects
     * @param ownerPassword              the owner role's password
     * @param testUser                   the test role, which acts as an
     *                                   application caller
     * @param testPassword               the test role's password
     * @param postgresImage              the default PostgreSQL image, used when
     *                                   the {@code postgres.image} system
     *                                   property is unset
     * @param masterResource             the master changelog classpath resource
     * @param databaseChangeLogTable     the Liquibase tracking table name
     * @param databaseChangeLogLockTable the Liquibase tracking lock table name
     * @param fixturesResource           the optional fixture changelog resource,
     *                                   or {@code null} when there is none
     * @param extensionInstaller         installs the project's extensions and
     *                                   grants into a database, or {@code null}
     *                                   when the project needs none
     */
    public record Configuration(String databaseName, String ownerUser, String ownerPassword,
                                String testUser, String testPassword, String postgresImage,
                                String masterResource, String databaseChangeLogTable,
                                String databaseChangeLogLockTable, String fixturesResource,
                                ExtensionInstaller extensionInstaller) {

        /**
         * The library's own defaults, used by its tests of the shared contracts:
         * a stock image, the conventional changelog fixture, the generic
         * Liquibase tracking-table names and no extensions.
         */
        public static final Configuration DEFAULT = new Configuration(
                "test", "test", "test", "test", "test", DEFAULT_POSTGRES_IMAGE,
                ChangelogTestSupport.MASTER_RESOURCE, "databasechangelog", "databasechangeloglock", null, null);

        /**
         * Validates the required values; only the fixture changelog may be absent.
         */
        public Configuration {
            databaseName = requireNonBlank(databaseName, "databaseName");
            ownerUser = requireNonBlank(ownerUser, "ownerUser");
            ownerPassword = requireNonBlank(ownerPassword, "ownerPassword");
            testUser = requireNonBlank(testUser, "testUser");
            testPassword = requireNonBlank(testPassword, "testPassword");
            postgresImage = requireNonBlank(postgresImage, "postgresImage");
            masterResource = requireNonBlank(masterResource, "masterResource");
            databaseChangeLogTable = requireNonBlank(databaseChangeLogTable, "databaseChangeLogTable");
            databaseChangeLogLockTable =
                    requireNonBlank(databaseChangeLogLockTable, "databaseChangeLogLockTable");
        }

        private static String requireNonBlank(String value, String name) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(name + " must not be blank");
            }
            return value;
        }

        /**
         * Returns the configuration without the passwords, so a failing test
         * cannot print them.
         *
         * @return a description that omits the passwords
         */
        @Override
        public String toString() {
            return "Configuration[databaseName=" + databaseName
                    + ", ownerUser=" + ownerUser
                    + ", testUser=" + testUser
                    + ", postgresImage=" + postgresImage
                    + ", masterResource=" + masterResource
                    + ", databaseChangeLogTable=" + databaseChangeLogTable
                    + ", databaseChangeLogLockTable=" + databaseChangeLogLockTable
                    + ", fixturesResource=" + fixturesResource
                    + ", extensionInstaller=" + (extensionInstaller != null) + "]";
        }

        /**
         * Installs the extensions and grants a project's image provides into a
         * database before the changelog runs. It receives a superuser connection
         * to the target database and must close nothing.
         */
        @FunctionalInterface
        public interface ExtensionInstaller {

            /**
             * Installs the extensions and grants.
             *
             * @param adminConnection a superuser connection to the target database
             * @throws SQLException if the installation fails
             */
            void install(Connection adminConnection) throws SQLException;
        }
    }
}
