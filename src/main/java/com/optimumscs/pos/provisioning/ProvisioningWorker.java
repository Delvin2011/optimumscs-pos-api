package com.optimumscs.pos.provisioning;

import com.optimumscs.pos.provisioning.ProvisioningQueue.Kind;
import com.optimumscs.pos.provisioning.ProvisioningQueue.Request;
import com.optimumscs.pos.tenancy.Customer;
import com.optimumscs.pos.tenancy.CustomerDirectory;
import com.optimumscs.pos.tenancy.CustomerStatus;
import com.optimumscs.pos.tenancy.secrets.SecretResolver;
import com.optimumscs.pos.tenancy.secrets.SecretStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * T3-2: the provisioning worker (docs/2026-12-01-customer-management.md). A separate process (the worker command in ops,
 * the app's image with another command); the web app never creates databases or logins. One request at a time from
 * {@link ProvisioningQueue}:
 *
 * <ul>
 *   <li>PROVISION: the stages of {@link Stage}, each recorded as a provisioning_runs row (PROVISION_&lt;STAGE&gt;) linked to the
 *       request. Each stage can run again without harm, so a retry, or another worker taking over after this one stopped,
 *       simply runs them all again. A failure ends the request FAILED with a short message (never a secret); the customer
 *       stays PROVISIONING, and the portal can queue it again.</li>
 *   <li>MIGRATE: T1-4's update of the customer's database ({@link CustomerMigrator}), as the migration command does it.</li>
 * </ul>
 *
 * <p>The database server is reached with the provisioner login (able to create databases and logins), used only here. The
 * new customer's passwords are generated here and stored in the {@link SecretStore} first: the app login's for the app,
 * the migration login's for the worker only. They are never printed, logged or put in a message.
 */
public final class ProvisioningWorker {
    public enum Stage { DATABASE, LOGINS, REGISTER, SCHEMA, MIGRATE, FIRST_ADMIN, ACTIVATE }

    /**
     * Where new customer databases go (as the app reaches them), the provisioner login, and the lease. AZ-1: elasticPool, the
     * Azure SQL elastic pool new databases are created in (required on Azure SQL; null on SQL Server).
     */
    public record Settings(String serverHost, int serverPort, String connectionOptions, String provisionerUsername,
                           String provisionerPassword, String collation, Duration lease, String elasticPool) {
    }

    /** AZ-1: what the connection options stored for a customer on Azure SQL always hold (its connections are encrypted). */
    static final String AZURE_SQL_OPTIONS = "encrypt=true;trustServerCertificate=false;hostNameInCertificate=*.database.windows.net";
    private static final Pattern AZURE_SQL_OPTION =
            Pattern.compile("(?i)\\s*(encrypt|trustServerCertificate|hostNameInCertificate)\\s*=.*");

    /** What happened to a request. {@code stage}: where it failed (null when it succeeded). */
    public record Handled(long requestId, String slug, Kind kind, boolean succeeded, Stage stage, String message) {
    }

    /** Tests only: runs before each stage; an exception there is that stage failing. */
    @FunctionalInterface
    interface StageHook {
        void before(Request request, Stage stage) throws Exception;
    }

    private static final String ACTION_PREFIX = "PROVISION_";

    private final JdbcTemplate platform;
    private final ProvisioningQueue queue;
    private final PlatformCustomers customers;
    private final SecretStore store;
    private final SecretResolver secrets;
    private final Settings settings;
    private final Clock clock;
    private final String worker;
    private final CustomerMigrator migrator;
    private StageHook hook = (request, stage) -> { };
    private Boolean azureSql;

    public ProvisioningWorker(JdbcTemplate platform, SecretStore store, SecretResolver secrets, Settings settings, Clock clock,
                              String worker) {
        this.platform = platform;
        this.queue = new ProvisioningQueue(platform, clock);
        this.customers = new PlatformCustomers(() -> platform.getDataSource().getConnection(), clock);
        this.store = store;
        this.secrets = secrets;
        this.settings = settings;
        this.clock = clock;
        this.worker = worker;
        this.migrator = new CustomerMigrator(secrets, clock, worker, List.of());
    }

    void setHook(StageHook hook) {
        this.hook = hook;
    }

    /** Handles the next request, if any. Empty when the queue is empty or this worker lost the request mid-way. */
    public Optional<Handled> runOnce() {
        var claimed = queue.claim(worker, settings.lease());
        if (claimed.isEmpty()) {
            return Optional.empty();
        }
        var request = claimed.get();
        var secretValues = new ArrayList<String>();
        Stage stage = null;
        try {
            if (request.kind() == Kind.MIGRATE) {
                if (!queue.renew(request.id(), worker, settings.lease(), Stage.MIGRATE.name())) {
                    return Optional.empty();
                }
                stage = Stage.MIGRATE;
                hook.before(request, stage);
                var result = migrator.migrate(platform, customer(request.slug()));
                if (result.notUpdated()) {
                    throw new StageFailed(result.message());
                }
            } else {
                for (var next : Stage.values()) {
                    if (!queue.renew(request.id(), worker, settings.lease(), next.name())) {
                        return Optional.empty();
                    }
                    stage = next;
                    runStage(request, next, secretValues);
                }
            }
            var message = request.kind() == Kind.MIGRATE ? "database updated" : "provisioned; " + request.slug() + " is ACTIVE";
            return queue.finish(request.id(), worker, true, message)
                    ? Optional.of(new Handled(request.id(), request.slug(), request.kind(), true, null, message)) : Optional.empty();
        } catch (Exception e) {
            var message = (stage == null ? "" : stage + ": ") + clean(e, secretValues);
            return queue.finish(request.id(), worker, false, message)
                    ? Optional.of(new Handled(request.id(), request.slug(), request.kind(), false, stage, message)) : Optional.empty();
        }
    }

    /** One stage, with its run row (RUNNING, then SUCCEEDED, UNCHANGED or FAILED). */
    private void runStage(Request request, Stage stage, List<String> secretValues) throws Exception {
        var started = Timestamp.from(clock.instant());
        var runId = platform.queryForObject("INSERT INTO provisioning_runs (tenant_id, tenant_slug, action, operator, started_at, outcome, request_id) "
                + "OUTPUT INSERTED.id VALUES (?, ?, ?, ?, ?, 'RUNNING', ?)", Long.class, request.tenantId(), request.slug(),
                ACTION_PREFIX + stage, cut(worker, 100), started, request.id());
        String outcome;
        String message;
        try {
            hook.before(request, stage);
            message = switch (stage) {
                case DATABASE -> database(request);
                case LOGINS -> logins(request, secretValues);
                case REGISTER -> register(request);
                case SCHEMA -> schema(request, secretValues);
                case MIGRATE -> migrate(request);
                case FIRST_ADMIN -> firstAdmin(request, secretValues);
                case ACTIVATE -> activate(request);
            };
            outcome = message.startsWith("unchanged") ? "UNCHANGED" : "SUCCEEDED";
        } catch (Exception e) {
            platform.update("UPDATE provisioning_runs SET finished_at = ?, outcome = 'FAILED', message = ? WHERE id = ?",
                    Timestamp.from(clock.instant()), cut(clean(e, secretValues), 1000), runId);
            throw e;
        }
        platform.update("UPDATE provisioning_runs SET finished_at = ?, outcome = ?, message = ? WHERE id = ?",
                Timestamp.from(clock.instant()), outcome, cut(message, 1000), runId);
    }

    // --- the stages ------------------------------------------------------------------------------------------------

    private String database(Request request) throws SQLException {
        var name = databaseName(request.slug());
        try (var master = provisioner("master"); var st = master.createStatement()) {
            // DB_ID and DATABASEPROPERTYEX answer only for the current database on Azure SQL (NULL for any other name);
            // sys.databases in master lists every database, on both servers.
            DatabaseLookup lookup = () -> {
                try (var rs = st.executeQuery("SELECT state_desc, collation_name FROM sys.databases WHERE name = N'" + name + "'")) {
                    return rs.next() ? new DatabaseState(rs.getString(1), rs.getString(2)) : null;
                }
            };
            var created = lookup.get() == null;
            var pool = elasticPool(azureSql(master), settings.elasticPool());
            if (created) {
                st.execute(createDatabase(name, settings.collation(), pool));
            } else if (pool != null) {
                try (var rs = st.executeQuery("SELECT o.elastic_pool_name FROM sys.database_service_objectives o "
                        + "JOIN sys.databases d ON d.database_id = o.database_id WHERE d.name = N'" + name + "'")) {
                    var actual = rs.next() ? rs.getString(1) : null;
                    if (!pool.equalsIgnoreCase(actual)) {
                        throw new StageFailed("database " + name + " is in the elastic pool " + actual + ", not " + pool);
                    }
                }
            }
            // At most half the lease: a slow start fails this attempt (a Retry adopts the database) before another worker takes over.
            var actual = waitUntilOnline(name, lookup, (int) Math.max(1, settings.lease().dividedBy(2).dividedBy(WAIT_EVERY)),
                    () -> Thread.sleep(WAIT_EVERY.toMillis()));
            if (!settings.collation().equalsIgnoreCase(actual)) {
                throw new StageFailed("database " + name + " has the collation " + actual + ", not " + settings.collation());
            }
            return (created ? "created " : "unchanged: ") + name + (pool == null ? "" : " (elastic pool " + pool + ")");
        }
    }

    record DatabaseState(String state, String collation) {
    }

    @FunctionalInterface
    interface DatabaseLookup {
        DatabaseState get() throws SQLException;
    }

    @FunctionalInterface
    interface Pause {
        void run() throws InterruptedException;
    }

    static final Duration WAIT_EVERY = Duration.ofSeconds(2);

    /**
     * Azure SQL may list a new database before it is ONLINE, and its collation is NULL until it takes connections. Looks
     * up to {@code attempts} times, pausing in between; returns the collation once the database is ONLINE with one.
     */
    static String waitUntilOnline(String name, DatabaseLookup lookup, int attempts, Pause pause) throws SQLException {
        DatabaseState state = null;
        for (int i = 0; i < attempts; i++) {
            if (i > 0) {
                try {
                    pause.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            state = lookup.get();
            if (state != null && "ONLINE".equals(state.state()) && state.collation() != null) {
                return state.collation();
            }
        }
        throw new StageFailed("database " + name + " isn't online yet (" + (state == null ? "not listed" : state.state())
                + "); retry in a few minutes");
    }

    private String logins(Request request, List<String> secretValues) throws SQLException {
        var slug = request.slug();
        var database = databaseName(slug);
        try (var master = provisioner("master"); var db = provisioner(database)) {
            for (var login : List.of(Login.app(slug), Login.migration(slug))) {
                String password;
                if (store.exists(login.passwordSecret(), login.audience())) {
                    password = secrets.resolve(login.passwordSecret());
                } else {
                    if (DatabaseLogins.exists(master, login.name())) {
                        throw new StageFailed("login " + login.name() + " already exists and wasn't made by the worker; it is left as it is");
                    }
                    password = DatabaseLogins.newPassword();
                    // Stored first: a worker stopping after this finds it, and sets the login's password to it.
                    store.put(login.loginSecret(), login.name(), login.audience());
                    store.put(login.passwordSecret(), password, login.audience());
                }
                secretValues.add(password);
                DatabaseLogins.createOrReset(master, login.name(), password, database, azureSql(master));
                DatabaseLogins.grant(db, login.name(), login.rights());
            }
        }
        return "logins " + Login.app(slug).name() + " (read, write, execute) and " + Login.migration(slug).name() + " (owner)";
    }

    private String register(Request request) throws SQLException {
        var slug = request.slug();
        var tenant = platform.queryForMap("SELECT display_name, status FROM tenants WHERE id = ?", request.tenantId());
        var hosts = platform.queryForList("SELECT host FROM tenant_hosts WHERE tenant_id = ? ORDER BY is_primary DESC, host",
                String.class, request.tenantId());
        var app = Login.app(slug);
        var migration = Login.migration(slug);
        var outcome = customers.register(new PlatformCustomers.Registration(slug, (String) tenant.get("display_name"), hosts,
                settings.serverHost(), settings.serverPort(), databaseName(slug), storedOptions(settings.connectionOptions(), azureSql()),
                app.loginSecret(), app.passwordSecret(), true, settings.collation(),
                CustomerStatus.valueOf((String) tenant.get("status")), migration.loginSecret(), migration.passwordSecret()), cut(worker, 100));
        if (outcome.result() == PlatformCustomers.Result.REFUSED) {
            throw new StageFailed(outcome.message());
        }
        return (outcome.result() == PlatformCustomers.Result.UNCHANGED ? "unchanged: " : "") + outcome.message();
    }

    private String schema(Request request, List<String> secretValues) throws Exception {
        var migration = Login.migration(request.slug());
        var password = secrets.resolve(migration.passwordSecret());
        secretValues.add(password);
        var built = CustomerDatabaseBuilder.build(CustomerMigrator.jdbcUrl(location(request.slug())), migration.name(), password,
                settings.collation(), true, true);
        return (built.resumed() && built.migrationsApplied() == 0 ? "unchanged: " : "")
                + "schema at version " + built.version() + " with the starter template";
    }

    private String migrate(Request request) {
        var result = migrator.migrate(platform, customer(request.slug()));
        if (result.notUpdated()) {
            throw new StageFailed(result.message());
        }
        return (result.outcome().equals("UNCHANGED") ? "unchanged: " : "") + "schema at version " + result.to();
    }

    private String firstAdmin(Request request, List<String> secretValues) throws Exception {
        if (request.firstAdminEmail() == null || request.firstAdminName() == null) {
            throw new StageFailed("the request has no first admin");
        }
        var migration = Login.migration(request.slug());
        var password = secrets.resolve(migration.passwordSecret());
        secretValues.add(password);
        try (var c = DriverManager.getConnection(CustomerMigrator.jdbcUrl(location(request.slug())), migration.name(), password)) {
            try (var st = c.createStatement(); var rs = st.executeQuery("SELECT COUNT(*) FROM [users] WHERE [role] = 'ADMIN' "
                    + "AND [active] = 1 AND [is_demo] = 0 AND [password] IS NOT NULL")) {
                rs.next();
                if (rs.getInt(1) > 0) {
                    return "unchanged: an admin has already set up their sign-in";
                }
            }
            var issued = FirstAdmins.create(c, clock, request.firstAdminName(), request.firstAdminEmail(), false, null, false);
            return "first admin ready (user " + issued.userId() + "); the operator sends their link from the portal";
        }
    }

    private String activate(Request request) throws SQLException {
        var status = platform.queryForObject("SELECT status FROM tenants WHERE id = ?", String.class, request.tenantId());
        if (!CustomerStatus.PROVISIONING.name().equals(status)) {
            return "unchanged: the customer is " + status + "; left as it is";
        }
        var outcome = customers.setStatus(request.slug(), CustomerStatus.ACTIVE, "ACTIVATE", cut(worker, 100));
        if (outcome.result() == PlatformCustomers.Result.REFUSED) {
            throw new StageFailed(outcome.message());
        }
        return outcome.message();
    }

    // --- names and connections -------------------------------------------------------------------------------------

    /** The customer's database: pos_&lt;slug with - as _&gt;, never a system database's name. */
    public static String databaseName(String slug) {
        return "pos_" + slug.replace('-', '_');
    }

    /** A customer's login with its secret names and who may read them. */
    record Login(String name, String loginSecret, String passwordSecret, SecretStore.Audience audience, DatabaseLogins.Rights rights) {
        static Login app(String slug) {
            return new Login(databaseName(slug) + "_app", slug + "-db-login", slug + "-db-password", SecretStore.Audience.APP,
                    DatabaseLogins.Rights.APP);
        }

        static Login migration(String slug) {
            return new Login(databaseName(slug) + "_migrate", slug + "-db-migration-login", slug + "-db-migration-password",
                    SecretStore.Audience.WORKER, DatabaseLogins.Rights.OWNER);
        }
    }

    /**
     * AZ-1: CREATE DATABASE, in the elastic pool when there is one (Azure SQL). The name, collation and pool are checked
     * before (databaseName, the command's patterns), so none can end its bracket.
     */
    static String createDatabase(String name, String collation, String pool) {
        var sql = "CREATE DATABASE [" + name + "] COLLATE " + collation;
        return pool == null ? sql : sql + " (SERVICE_OBJECTIVE = ELASTIC_POOL(name = [" + pool.replace("]", "]]") + "]))";
    }

    /** AZ-1: the pool to create in: required on Azure SQL, refused on SQL Server (no pools there). */
    static String elasticPool(boolean azureSql, String configured) {
        var pool = blankToNull(configured);
        if (azureSql && pool == null) {
            throw new StageFailed("the server is Azure SQL: PROVISIONING_ELASTIC_POOL must name the elastic pool");
        }
        if (!azureSql && pool != null) {
            throw new StageFailed("PROVISIONING_ELASTIC_POOL is set, but the server isn't Azure SQL");
        }
        return pool;
    }

    /**
     * AZ-1: the connection options stored for the customer (the app's and the migration job's connections to it). On SQL
     * Server as configured; on Azure SQL the configured ones with {@link #AZURE_SQL_OPTIONS} in place of any encrypt,
     * trustServerCertificate or hostNameInCertificate.
     */
    static String storedOptions(String configured, boolean azureSql) {
        if (!azureSql) {
            return blankToNull(configured);
        }
        var kept = new ArrayList<String>();
        for (var option : (configured == null ? "" : configured).split(";")) {
            if (!option.isBlank() && !AZURE_SQL_OPTION.matcher(option).matches()) {
                kept.add(option.trim());
            }
        }
        kept.add(AZURE_SQL_OPTIONS);
        return String.join(";", kept);
    }

    /** AZ-1: whether the server is Azure SQL Database (engine edition 5); asked once. */
    private boolean azureSql(Connection master) throws SQLException {
        if (azureSql == null) {
            try (var st = master.createStatement(); var rs = st.executeQuery("SELECT CAST(SERVERPROPERTY('EngineEdition') AS int)")) {
                azureSql = rs.next() && rs.getInt(1) == 5;
            }
        }
        return azureSql;
    }

    private boolean azureSql() throws SQLException {
        if (azureSql == null) {
            try (var master = provisioner("master")) {
                return azureSql(master);
            }
        }
        return azureSql;
    }

    private Customer.DatabaseLocation location(String slug) {
        return customer(slug).database();
    }

    private Customer customer(String slug) {
        return new CustomerDirectory(platform, clock, Duration.ZERO).findBySlug(slug)
                .orElseThrow(() -> new StageFailed("no customer " + slug));
    }

    private Connection provisioner(String database) throws SQLException {
        var url = new StringBuilder("jdbc:sqlserver://").append(settings.serverHost()).append(':').append(settings.serverPort())
                .append(";databaseName={").append(database.replace("}", "}}")).append('}');
        if (settings.connectionOptions() != null && !settings.connectionOptions().isBlank()) {
            url.append(';').append(settings.connectionOptions().trim());
        }
        return DriverManager.getConnection(url.toString(), settings.provisionerUsername(), settings.provisionerPassword());
    }

    /** An error as one line with no password in it: every password this request used is blanked, and the provisioner's. */
    private String clean(Exception e, List<String> secretValues) {
        if (e instanceof StageFailed) {
            return e.getMessage();
        }
        var text = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        text = text.replaceAll("\\s+", " ").trim();
        var values = new ArrayList<>(secretValues);
        values.add(settings.provisionerPassword());
        for (var value : values) {
            if (value != null && !value.isEmpty()) {
                text = text.replace(value, "[password]");
            }
        }
        if (settings.provisionerUsername() != null && !settings.provisionerUsername().isEmpty()) {
            text = text.replace("'" + settings.provisionerUsername() + "'", "'[login]'");
        }
        return cut(text, 1000);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String cut(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }

    /** A stage that can't go on, with a message for the operator (never a secret). */
    static final class StageFailed extends RuntimeException {
        StageFailed(String message) {
            super(message);
        }
    }
}
