package com.optimumscs.pos.provisioning;

import com.optimumscs.pos.provisioning.ProvisioningQueue.Kind;
import com.optimumscs.pos.provisioning.ProvisioningWorker.Stage;
import com.optimumscs.pos.support.baseline.ThrowawayDatabase;
import com.optimumscs.pos.tenancy.secrets.FileSecretResolver;
import com.optimumscs.pos.tenancy.secrets.FileSecretStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * T3-2: the provisioning worker against the test server, with a throwaway platform database, throwaway customer databases
 * (pos_t32…) and logins, all dropped afterwards. A request goes to ACTIVE through every stage and the app login can
 * serve the customer; a failure at each stage is recorded and a retry reaches ACTIVE; a worker that stops mid-way is
 * taken over once its lease runs out; two workers never handle the same request; a MIGRATE request updates the database;
 * a login the worker didn't make is left alone; no password reaches the output, a run row or a request. Skipped when the
 * test login can't create databases and logins.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class ProvisioningWorkerIntegrationTests {
    private static final Duration LEASE = Duration.ofMinutes(5);
    private static final Pattern SERVER = Pattern.compile("jdbc:sqlserver://([^:;]+)(?::(\\d+))?;?(.*)");

    @Autowired
    private Environment environment;

    private ThrowawayDatabase platformDb;
    private JdbcTemplate platform;
    private ProvisioningWorker.Settings settings;
    private Path appFolder;
    private Path workerFolder;
    private String url;
    private String username;
    private String password;
    private final List<String> slugs = new ArrayList<>();
    private final List<String> extraLogins = new ArrayList<>();

    @BeforeAll
    void setUp() throws Exception {
        url = environment.getRequiredProperty("spring.datasource.url");
        username = environment.getRequiredProperty("spring.datasource.username");
        password = environment.getRequiredProperty("spring.datasource.password");
        Assumptions.assumeTrue(ThrowawayDatabase.canCreate(url, username, password) && canCreateLogins(),
                "the test login can't create databases and logins");
        platformDb = ThrowawayDatabase.create(url, username, password, "T32Platform", CustomerDatabaseBuilder.DEFAULT_COLLATION);
        platformDb.flyway("classpath:db/platform").migrate();
        platform = new JdbcTemplate(new DriverManagerDataSource(platformDb.url(), username, password));
        var matcher = SERVER.matcher(url);
        assertThat(matcher.matches()).isTrue();
        var options = matcher.group(3).replaceAll("(?i)databaseName=[^;]*;?", "").replaceAll(";$", "");
        settings = new ProvisioningWorker.Settings(matcher.group(1), matcher.group(2) == null ? 1433 : Integer.parseInt(matcher.group(2)),
                options, username, password, CustomerDatabaseBuilder.DEFAULT_COLLATION, LEASE, null);
        var root = Files.createTempDirectory("t32-secrets");
        appFolder = root.resolve("app");
        workerFolder = root.resolve("worker");
    }

    @AfterAll
    void tearDown() throws SQLException {
        if (platformDb == null) {
            return;
        }
        try (var master = DriverManager.getConnection(ThrowawayDatabaseUrls.master(url), username, password); var st = master.createStatement()) {
            for (var slug : slugs) {
                var db = ProvisioningWorker.databaseName(slug);
                st.execute("IF DB_ID(N'" + db + "') IS NOT NULL BEGIN ALTER DATABASE [" + db + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; "
                        + "DROP DATABASE [" + db + "]; END");
                for (var login : List.of(db + "_app", db + "_migrate")) {
                    st.execute("IF SUSER_ID(N'" + login + "') IS NOT NULL DROP LOGIN [" + login + "]");
                }
            }
            for (var login : extraLogins) {
                st.execute("IF SUSER_ID(N'" + login + "') IS NOT NULL DROP LOGIN [" + login + "]");
            }
        }
        platformDb.close();
    }

    @Test
    void aRequest_goesThroughEveryStage_toActive_andTheAppLoginServesTheCustomer(CapturedOutput output) throws Exception {
        var slug = newCustomer();
        var handled = worker("w1").runOnce();

        assertThat(handled).hasValueSatisfying(h -> assertThat(h.succeeded()).as(h.message()).isTrue());
        assertThat(status(slug)).isEqualTo("ACTIVE");
        var request = platform.queryForMap("SELECT state, first_admin_name, first_admin_email, attempts FROM provisioning_requests "
                + "WHERE id = ?", handled.get().requestId());
        assertThat(request).containsEntry("state", "SUCCEEDED").containsEntry("first_admin_name", null)
                .containsEntry("first_admin_email", null).containsEntry("attempts", 1);
        assertThat(platform.queryForList("SELECT CONCAT(action, ':', outcome) FROM provisioning_runs WHERE request_id = ? ORDER BY id",
                String.class, handled.get().requestId())).containsExactly("PROVISION_DATABASE:SUCCEEDED", "PROVISION_LOGINS:SUCCEEDED",
                "PROVISION_REGISTER:SUCCEEDED", "PROVISION_SCHEMA:SUCCEEDED", "PROVISION_MIGRATE:UNCHANGED",
                "PROVISION_FIRST_ADMIN:SUCCEEDED", "PROVISION_ACTIVATE:SUCCEEDED");
        var database = platform.queryForMap("SELECT d.database_name, d.login_secret_name, d.password_secret_name, "
                + "d.migration_login_secret_name, d.migration_password_secret_name, CAST(d.built_from_baseline AS int) AS baseline, "
                + "d.last_migrated_version, d.connection_options FROM tenant_databases d JOIN tenants t ON t.id = d.tenant_id "
                + "WHERE t.slug = ?", slug);
        // AZ-1: on SQL Server the stored options are the configured ones, unchanged.
        assertThat(database.get("connection_options")).isEqualTo(settings.connectionOptions().isBlank() ? null : settings.connectionOptions().trim());
        assertThat(database).containsEntry("database_name", "pos_" + slug).containsEntry("login_secret_name", slug + "-db-login")
                .containsEntry("password_secret_name", slug + "-db-password").containsEntry("migration_login_secret_name", slug + "-db-migration-login")
                .containsEntry("migration_password_secret_name", slug + "-db-migration-password").containsEntry("baseline", 1);
        assertThat(database.get("last_migrated_version")).isNotNull();

        // The app's secrets in the app folder only; the migration login's in the worker's only.
        var app = new FileSecretResolver(List.of(appFolder));
        assertThat(app.find(slug + "-db-password")).isPresent();
        assertThat(app.find(slug + "-db-migration-password")).isEmpty();
        var appPassword = app.resolve(slug + "-db-password");
        var migrationPassword = new FileSecretResolver(List.of(workerFolder)).resolve(slug + "-db-migration-password");
        assertThat(appPassword).hasSize(32).isNotEqualTo(migrationPassword);

        // The app login: the first admin there, with no credentials and no link yet; it can't change the schema.
        try (var c = DriverManager.getConnection(customerUrl(slug), app.resolve(slug + "-db-login"), appPassword); var st = c.createStatement()) {
            try (var rs = st.executeQuery("SELECT COUNT(*) FROM users WHERE email = 'first@" + slug + ".test' AND role = 'ADMIN' "
                    + "AND password IS NULL AND is_demo = 0")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
            try (var rs = st.executeQuery("SELECT COUNT(*) FROM user_invites")) {
                rs.next();
                assertThat(rs.getInt(1)).isZero();
            }
            assertThatThrownBy(() -> st.execute("CREATE TABLE t32_probe (id int)")).isInstanceOf(SQLException.class);
        }

        // Nothing secret anywhere it could be read.
        var written = String.join("\n", platform.queryForList("SELECT ISNULL(message, '') FROM provisioning_runs", String.class))
                + String.join("\n", platform.queryForList("SELECT ISNULL(message, '') FROM provisioning_requests", String.class));
        for (var secret : List.of(appPassword, migrationPassword, password)) {
            assertThat(output.getAll()).doesNotContain(secret);
            assertThat(written).doesNotContain(secret);
            assertThat(handled.get().message()).doesNotContain(secret);
        }
    }

    @Test
    void aFailureAtEachStage_isRecorded_theCustomerStaysProvisioning_andARetryReachesActive() throws Exception {
        for (var stage : Stage.values()) {
            var slug = newCustomer();
            var failing = worker("w1");
            failing.setHook((request, at) -> {
                if (at == stage) {
                    throw new IllegalStateException("injected failure at " + at);
                }
            });
            var failed = failing.runOnce().orElseThrow();
            assertThat(failed.succeeded()).isFalse();
            assertThat(failed.stage()).isEqualTo(stage);
            assertThat(failed.message()).isEqualTo(stage + ": injected failure at " + stage);
            assertThat(status(slug)).as(stage.name()).isEqualTo("PROVISIONING");
            assertThat(platform.queryForObject("SELECT state FROM provisioning_requests WHERE id = ?", String.class, failed.requestId()))
                    .isEqualTo("FAILED");
            assertThat(platform.queryForObject("SELECT outcome FROM provisioning_runs WHERE request_id = ? AND action = ?", String.class,
                    failed.requestId(), "PROVISION_" + stage)).isEqualTo("FAILED");

            // The portal's retry: a new request; every stage runs again, the ones done before changing nothing.
            new ProvisioningQueue(platform, Clock.systemUTC()).enqueue(tenantId(slug), Kind.PROVISION, "operator@test", "First Admin",
                    "first@" + slug + ".test");
            var retried = worker("w1").runOnce().orElseThrow();
            assertThat(retried.succeeded()).as(stage + ": " + retried.message()).isTrue();
            assertThat(status(slug)).isEqualTo("ACTIVE");
        }
    }

    @Test
    void aWorkerThatStopsMidway_isTakenOverOnceItsLeaseRunsOut() throws Exception {
        var slug = newCustomer();
        var stopping = worker("w1");
        stopping.setHook((request, at) -> {
            if (at == Stage.SCHEMA) {
                throw new Stopped();
            }
        });
        assertThatThrownBy(stopping::runOnce).isInstanceOf(Stopped.class);
        var requestId = platform.queryForObject("SELECT r.id FROM provisioning_requests r JOIN tenants t ON t.id = r.tenant_id "
                + "WHERE t.slug = ?", Long.class, slug);
        assertThat(platform.queryForObject("SELECT CONCAT(state, ':', worker, ':', stage) FROM provisioning_requests WHERE id = ?",
                String.class, requestId)).isEqualTo("RUNNING:w1:SCHEMA");

        // Before the lease runs out, nobody takes it; after, another worker does and finishes it.
        assertThat(worker("w2").runOnce()).isEmpty();
        var later = new ProvisioningWorker(platform, store(), resolver(), settings, Clock.offset(Clock.systemUTC(), LEASE.plusMinutes(1)), "w2");
        var handled = later.runOnce().orElseThrow();
        assertThat(handled.succeeded()).as(handled.message()).isTrue();
        assertThat(status(slug)).isEqualTo("ACTIVE");
        assertThat(platform.queryForObject("SELECT CONCAT(attempts, ':', worker) FROM provisioning_requests WHERE id = ?", String.class, requestId))
                .isEqualTo("2:w2");
        // The stage the stopped worker left running is closed as FAILED; the takeover ran every stage again.
        assertThat(platform.queryForList("SELECT CONCAT(action, ':', outcome) FROM provisioning_runs WHERE request_id = ? AND outcome = 'FAILED'",
                String.class, requestId)).containsExactly("PROVISION_SCHEMA:FAILED");
        // The stopped worker can't finish or renew it any more.
        var queue = new ProvisioningQueue(platform, Clock.systemUTC());
        assertThat(queue.renew(requestId, "w1", LEASE, "ACTIVATE")).isFalse();
        assertThat(queue.finish(requestId, "w1", false, "late")).isFalse();
    }

    @Test
    void twoWorkers_neverHandleTheSameRequest() throws Exception {
        var slug = newCustomer();
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> { start.await(); return worker("w1").runOnce(); });
            var b = pool.submit(() -> { start.await(); return worker("w2").runOnce(); });
            start.countDown();
            List<Optional<ProvisioningWorker.Handled>> results = List.of(a.get(5, TimeUnit.MINUTES), b.get(5, TimeUnit.MINUTES));
            assertThat(results.stream().filter(Optional::isPresent).count()).isEqualTo(1);
            assertThat(results.stream().flatMap(Optional::stream).findFirst().orElseThrow().succeeded()).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(status(slug)).isEqualTo("ACTIVE");
        assertThat(platform.queryForObject("SELECT COUNT(*) FROM provisioning_runs r JOIN provisioning_requests q ON q.id = r.request_id "
                + "JOIN tenants t ON t.id = q.tenant_id WHERE t.slug = ?", Integer.class, slug)).isEqualTo(Stage.values().length);
    }

    @Test
    void aMigrateRequest_updatesTheCustomersDatabase_asTheMigrationCommandDoes() throws Exception {
        var slug = newCustomer();
        assertThat(worker("w1").runOnce().orElseThrow().succeeded()).isTrue();
        var queue = new ProvisioningQueue(platform, Clock.systemUTC());
        var id = queue.enqueue(tenantId(slug), Kind.MIGRATE, "operator@test", null, null);

        var handled = worker("w1").runOnce().orElseThrow();
        assertThat(handled.requestId()).isEqualTo(id);
        assertThat(handled.succeeded()).as(handled.message()).isTrue();
        assertThat(platform.queryForObject("SELECT TOP (1) outcome FROM provisioning_runs WHERE tenant_slug = ? AND action = 'MIGRATE' "
                + "ORDER BY id DESC", String.class, slug)).isEqualTo("UNCHANGED");
        assertThat(worker("w1").runOnce()).as("nothing left").isEmpty();
    }

    @Test
    void aLoginTheWorkerDidntMake_isLeftAlone() throws Exception {
        var slug = newCustomer();
        var login = ProvisioningWorker.databaseName(slug) + "_app";
        var theirs = "Their-Own-" + UUID.randomUUID();
        try (var master = DriverManager.getConnection(ThrowawayDatabaseUrls.master(url), username, password); var st = master.createStatement()) {
            st.execute("CREATE LOGIN [" + login + "] WITH PASSWORD = N'" + theirs + "', CHECK_POLICY = OFF");
        }
        var handled = worker("w1").runOnce().orElseThrow();
        assertThat(handled.succeeded()).isFalse();
        assertThat(handled.stage()).isEqualTo(Stage.LOGINS);
        assertThat(handled.message()).isEqualTo("LOGINS: login " + login + " already exists and wasn't made by the worker; it is left as it is");
        // Its password is still theirs.
        try (var c = DriverManager.getConnection(ThrowawayDatabaseUrls.master(url), login, theirs)) {
            assertThat(c.isValid(5)).isTrue();
        }
        assertThat(status(slug)).isEqualTo("PROVISIONING");
    }

    // --- helpers -------------------------------------------------------------------------------------------------------

    /** A Stopped worker: an Error, so the worker records nothing, as if its process ended. */
    private static final class Stopped extends Error {
    }

    private ProvisioningWorker worker(String id) {
        return new ProvisioningWorker(platform, store(), resolver(), settings, Clock.systemUTC(), id);
    }

    private FileSecretStore store() {
        return new FileSecretStore(appFolder, workerFolder);
    }

    private FileSecretResolver resolver() {
        return new FileSecretResolver(List.of(appFolder, workerFolder));
    }

    /** A customer as the portal creates it: PROVISIONING, its address, a PROVISION request with its first admin. */
    private String newCustomer() {
        var slug = "t32" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        slugs.add(slug);
        extraLogins.add(ProvisioningWorker.databaseName(slug) + "_app");
        var id = platform.queryForObject("INSERT INTO tenants (slug, display_name, status) OUTPUT INSERTED.id VALUES (?, ?, 'PROVISIONING')",
                Long.class, slug, "Customer " + slug);
        platform.update("INSERT INTO tenant_hosts (tenant_id, host, is_primary) VALUES (?, ?, 1)", id, slug + ".pos.test");
        new ProvisioningQueue(platform, Clock.systemUTC()).enqueue(id, Kind.PROVISION, "operator@test", "First Admin", "first@" + slug + ".test");
        return slug;
    }

    private long tenantId(String slug) {
        return platform.queryForObject("SELECT id FROM tenants WHERE slug = ?", Long.class, slug);
    }

    private String status(String slug) {
        return platform.queryForObject("SELECT status FROM tenants WHERE slug = ?", String.class, slug);
    }

    private String customerUrl(String slug) {
        return ThrowawayDatabaseUrls.withDatabase(url, ProvisioningWorker.databaseName(slug));
    }

    private boolean canCreateLogins() {
        try (var c = DriverManager.getConnection(ThrowawayDatabaseUrls.master(url), username, password); var st = c.createStatement();
             var rs = st.executeQuery("SELECT HAS_PERMS_BY_NAME(NULL, NULL, 'ALTER ANY LOGIN')")) {
            return rs.next() && rs.getInt(1) == 1;
        } catch (SQLException e) {
            return false;
        }
    }

    /** The test server's URL with another database. */
    private static final class ThrowawayDatabaseUrls {
        static String master(String url) {
            return withDatabase(url, "master");
        }

        static String withDatabase(String url, String database) {
            var matcher = Pattern.compile("(?i)databaseName=([^;]*)").matcher(url);
            return matcher.find() ? matcher.replaceFirst("databaseName=" + database) : url + ";databaseName=" + database;
        }
    }
}
