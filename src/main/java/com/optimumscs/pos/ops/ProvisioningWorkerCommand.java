package com.optimumscs.pos.ops;

import com.optimumscs.pos.provisioning.CustomerDatabaseBuilder;
import com.optimumscs.pos.provisioning.CustomerMigrator;
import com.optimumscs.pos.provisioning.ProvisioningWorker;
import com.optimumscs.pos.provisioning.QuietFlyway;
import com.optimumscs.pos.tenancy.PlatformDatabase;
import com.optimumscs.pos.tenancy.secrets.FileSecretResolver;
import com.optimumscs.pos.tenancy.secrets.FileSecretStore;
import com.optimumscs.pos.tenancy.secrets.MissingSecretException;
import com.optimumscs.pos.tenancy.secrets.SecretNames;
import com.optimumscs.pos.tenancy.secrets.SecretResolver;
import com.optimumscs.pos.tenancy.secrets.SecretSources;
import com.optimumscs.pos.tenancy.secrets.SecretStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * T3-2: the provisioning worker as a process (docs/2026-12-01-customer-management.md): the app's image with this
 * command. It takes the portal's requests from the platform database one at a time ({@link ProvisioningWorker}): new
 * customers (database, logins, schema, first admin, ACTIVE) and database updates. The web app never creates databases
 * or logins; this process does, with the provisioner login, which only it is given.
 *
 * <pre>
 * java -cp app.jar -Dloader.main=com.optimumscs.pos.ops.ProvisioningWorkerCommand \
 *      org.springframework.boot.loader.launch.PropertiesLauncher [--once]
 * </pre>
 *
 * <p>Settings, from the environment only, never printed:
 * <ul>
 *   <li>APP_TENANCY_PLATFORM_URL, _USERNAME, _PASSWORD: the platform database (its own migrations are applied first);</li>
 *   <li>PROVISIONING_SQL_SERVER, PROVISIONING_SQL_PORT (1433), PROVISIONING_SQL_OPTIONS: where new customer databases go,
 *       as the app reaches them; PROVISIONING_SQL_USERNAME, PROVISIONING_SQL_PASSWORD: the provisioner login (creates
 *       databases and logins);</li>
 *   <li>PROVISIONING_SECRETS_APP, PROVISIONING_SECRETS_WORKER: the secret store's two folders; AZ-1: with
 *       APP_SECRETS_SOURCE=key-vault instead APP_SECRETS_APPVAULT and APP_SECRETS_OPSVAULT (Key Vault only:
 *       {@link SecretSources});</li>
 *   <li>PROVISIONING_COLLATION (SQL_Latin1_General_CP1_CI_AS), PROVISIONING_POLL_SECONDS (5), PROVISIONING_LEASE_SECONDS (300).</li>
 *   <li>AZ-1: PROVISIONING_ELASTIC_POOL: on Azure SQL, the elastic pool new customer databases are created in (required
 *       there; not set on SQL Server).</li>
 * </ul>
 * Secrets are read from the environment (SECRET_&lt;NAME&gt;, e.g. the stack's own customers' migration logins), then the
 * store's two folders.
 *
 * <p>It runs until stopped, polling the queue; {@code --once}: handles what is queued, then exits (an Azure job). One line
 * per request handled; nothing printed holds a password, a login's password or a connection string with credentials. Exit
 * codes (--once): 0 every request succeeded (or none), 2 usage, 4 a request failed.
 */
public final class ProvisioningWorkerCommand {
    public static final int OK = 0;
    public static final int USAGE = 2;
    public static final int FAILED = 4;

    private static final Pattern COLLATION = Pattern.compile("[A-Za-z0-9_]{1,128}");
    /** AZ-1: an Azure SQL elastic pool's name. */
    private static final Pattern ELASTIC_POOL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern SERVER = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    private static final Pattern CREDENTIALS = Pattern.compile("(?i)password|pwd|user|uid\\s*=|secret");

    private ProvisioningWorkerCommand() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        var once = false;
        for (var arg : args) {
            if ("--once".equals(arg)) {
                once = true;
            } else {
                err.println("Unknown option: " + arg + "\nUsage: ProvisioningWorkerCommand [--once]");
                return USAGE;
            }
        }
        SecretSources.Source source;
        try {
            source = SecretSources.source(env.get("APP_SECRETS_SOURCE"));
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage() + ".");
            return USAGE;
        }
        var keyVault = source == SecretSources.Source.KEY_VAULT;
        var missing = List.of("APP_TENANCY_PLATFORM_URL", "APP_TENANCY_PLATFORM_USERNAME", "APP_TENANCY_PLATFORM_PASSWORD",
                "PROVISIONING_SQL_SERVER", "PROVISIONING_SQL_USERNAME", "PROVISIONING_SQL_PASSWORD",
                keyVault ? "APP_SECRETS_APPVAULT" : "PROVISIONING_SECRETS_APP",
                keyVault ? "APP_SECRETS_OPSVAULT" : "PROVISIONING_SECRETS_WORKER").stream().filter(name -> blank(env.get(name))).toList();
        if (!missing.isEmpty()) {
            err.println("Not set: " + String.join(", ", missing) + ".");
            return USAGE;
        }
        var platformUrl = env.get("APP_TENANCY_PLATFORM_URL");
        var server = env.get("PROVISIONING_SQL_SERVER").trim();
        var options = env.getOrDefault("PROVISIONING_SQL_OPTIONS", "");
        var collation = blank(env.get("PROVISIONING_COLLATION")) ? CustomerDatabaseBuilder.DEFAULT_COLLATION : env.get("PROVISIONING_COLLATION").trim();
        var elasticPool = blank(env.get("PROVISIONING_ELASTIC_POOL")) ? null : env.get("PROVISIONING_ELASTIC_POOL").trim();
        int port;
        long pollSeconds;
        long leaseSeconds;
        try {
            port = Integer.parseInt(env.getOrDefault("PROVISIONING_SQL_PORT", "1433").trim());
            pollSeconds = Long.parseLong(env.getOrDefault("PROVISIONING_POLL_SECONDS", "5").trim());
            leaseSeconds = Long.parseLong(env.getOrDefault("PROVISIONING_LEASE_SECONDS", "300").trim());
        } catch (NumberFormatException e) {
            err.println("PROVISIONING_SQL_PORT, PROVISIONING_POLL_SECONDS and PROVISIONING_LEASE_SECONDS must be numbers.");
            return USAGE;
        }
        if (Pattern.compile("(?i)[;?&](user|username|password|pwd|uid)\\s*=").matcher(platformUrl).find()
                || CREDENTIALS.matcher(options).find()) {
            err.println("APP_TENANCY_PLATFORM_URL and PROVISIONING_SQL_OPTIONS must not hold a user or password.");
            return USAGE;
        }
        if (!SERVER.matcher(server).matches() || port < 1 || port > 65535 || !COLLATION.matcher(collation).matches()
                || pollSeconds < 1 || leaseSeconds < 30 || (elasticPool != null && !ELASTIC_POOL.matcher(elasticPool).matches())) {
            err.println("PROVISIONING_SQL_SERVER must be a host name, PROVISIONING_SQL_PORT 1-65535, PROVISIONING_COLLATION a "
                    + "collation name, PROVISIONING_POLL_SECONDS at least 1, PROVISIONING_LEASE_SECONDS at least 30, "
                    + "PROVISIONING_ELASTIC_POOL an elastic pool's name.");
            return USAGE;
        }

        SecretResolver secrets;
        SecretStore store;
        if (keyVault) {
            // AZ-1: both vaults, Key Vault only (the provisioner's own password stays PROVISIONING_SQL_PASSWORD).
            try {
                var vaults = SecretSources.keyVault(env::get, true);
                secrets = vaults;
                store = vaults;
            } catch (IllegalArgumentException e) {
                err.println(e.getMessage() + ".");
                return USAGE;
            }
        } else {
            var appFolder = Path.of(env.get("PROVISIONING_SECRETS_APP").trim());
            var workerFolder = Path.of(env.get("PROVISIONING_SECRETS_WORKER").trim());
            var files = new FileSecretResolver(List.of(appFolder, workerFolder));
            secrets = name -> {
                var variable = SecretNames.environmentVariable(name);
                var value = env.get(variable);
                if (value != null && !value.isEmpty()) {
                    return value;
                }
                return files.find(name).orElseThrow(() -> new MissingSecretException(name, "environment variable " + variable
                        + ", or " + files.where(name)));
            };
            store = new FileSecretStore(appFolder, workerFolder);
        }
        var settings = new ProvisioningWorker.Settings(server, port, options, env.get("PROVISIONING_SQL_USERNAME"),
                env.get("PROVISIONING_SQL_PASSWORD"), collation, Duration.ofSeconds(leaseSeconds), elasticPool);
        var id = workerId();
        ProvisioningWorker worker;
        try {
            QuietFlyway.configure(platformUrl, env.get("APP_TENANCY_PLATFORM_USERNAME"), env.get("APP_TENANCY_PLATFORM_PASSWORD"),
                    PlatformDatabase.LOCATION).load().migrate();
            var platform = new JdbcTemplate(new DriverManagerDataSource(platformUrl, env.get("APP_TENANCY_PLATFORM_USERNAME"),
                    env.get("APP_TENANCY_PLATFORM_PASSWORD")));
            worker = new ProvisioningWorker(platform, store, secrets, settings,
                    Clock.systemUTC(), id);
        } catch (RuntimeException e) {
            err.println("Failed: the platform database: " + CustomerMigrator.oneLine(e));
            return FAILED;
        }
        out.println("Provisioning worker " + id + (once ? ": handling what is queued, then stopping." : ": polling every " + pollSeconds + " s."));
        var failures = 0;
        while (true) {
            try {
                var handled = worker.runOnce();
                if (handled.isPresent()) {
                    var h = handled.get();
                    out.println("request " + h.requestId() + " " + h.slug() + " " + h.kind() + ": "
                            + (h.succeeded() ? "SUCCEEDED, " : "FAILED, ") + h.message());
                    failures += h.succeeded() ? 0 : 1;
                    continue;
                }
                if (once) {
                    return failures == 0 ? OK : FAILED;
                }
            } catch (RuntimeException e) {
                // The platform database unreachable for a moment: said once per poll, then tried again.
                err.println("The queue couldn't be read: " + CustomerMigrator.oneLine(e));
                if (once) {
                    return FAILED;
                }
            }
            try {
                Thread.sleep(pollSeconds * 1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return OK;
            }
        }
    }

    /** The worker's id on the requests it claims: its host name and process id. */
    private static String workerId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "worker";
        }
        return host + "/" + ManagementFactory.getRuntimeMXBean().getPid();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
