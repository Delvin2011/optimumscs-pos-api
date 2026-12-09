package com.optimumscs.pos.ops;

import com.optimumscs.pos.tenancy.Customer;
import com.optimumscs.pos.tenancy.CustomerDirectory;
import com.optimumscs.pos.tenancy.CustomerNames;
import com.optimumscs.pos.tenancy.CustomerStatus;
import com.optimumscs.pos.tenancy.PlatformDatabase;
import com.optimumscs.pos.tenancy.secrets.FileSecretResolver;
import com.optimumscs.pos.tenancy.secrets.MissingSecretException;
import com.optimumscs.pos.tenancy.secrets.SecretNames;
import com.optimumscs.pos.tenancy.secrets.SecretResolver;
import com.optimumscs.pos.tenancy.secrets.SecretSources;
import com.optimumscs.pos.provisioning.CustomerMigrator;
import com.optimumscs.pos.provisioning.CustomerMigrator.Result;
import com.optimumscs.pos.provisioning.QuietFlyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * T1-4: the operator's command that updates customer databases with the customer migrations
 * (docs/2026-11-26-customer-migrations.md). The app never migrates a customer database; this
 * command does, before a new app version starts. Run like the other operator commands:
 *
 * <pre>
 * java -cp app.jar -Dloader.main=com.optimumscs.pos.ops.MigrateCustomersCommand \
 *      org.springframework.boot.loader.launch.PropertiesLauncher [--customer SLUG] [--dry-run]
 * </pre>
 *
 * <ul>
 *   <li>Which customers: every ACTIVE and MIGRATION_FAILED customer; with {@code --customer}, that one only, which may
 *       also be SUSPENDED or PROVISIONING (its status is then left as it is). Never ARCHIVED.</li>
 *   <li>One at a time. Each: a provisioning_runs row (MIGRATE); the collation checked; Flyway with T0-7's settings
 *       ({@code db/migration}, plus {@code db/baseline} for a database built from it; no baseline-on-migrate, clean
 *       disabled), logged in as the customer's MIGRATION login (secret names from the platform database, values from
 *       {@link SecretResolver}). Success fills last_migrated_version and a MIGRATION_FAILED customer becomes ACTIVE; a
 *       failure makes an ACTIVE customer MIGRATION_FAILED (the app answers 503 CUSTOMER_UNAVAILABLE) and the command
 *       goes on with the next. A customer with no migration login registered, or a missing secret, is REFUSED
 *       (nothing changed).</li>
 *   <li>{@code --dry-run}: connects, checks the collation and reports what would be applied; writes nothing.</li>
 *   <li>Run twice, the second run has nothing to do (UNCHANGED). Two copies at the same time take turns on Flyway's lock
 *       (sp_getapplock per database, taken for each migration, waits up to an hour): each migration is applied by
 *       exactly one of them, and the other waits and skips it; both end SUCCEEDED or UNCHANGED.</li>
 * </ul>
 *
 * <p>T3-2: one customer's update is {@link CustomerMigrator}, which the provisioning worker calls too.
 *
 * <p>The platform database: APP_TENANCY_PLATFORM_URL, _USERNAME and _PASSWORD; its own migrations are applied first.
 * Secrets locally: the environment (SECRET_&lt;NAME&gt;, {@link SecretNames}), then (T3-2) the folders of
 * APP_SECRETS_DIRECTORIES; AZ-1: in Azure (APP_SECRETS_SOURCE=key-vault) the APP and OPS vaults
 * ({@link SecretSources}). Flyway's own logging is
 * off; nothing printed or stored holds a password, a login or a URL with credentials. Exit codes: 0 every customer
 * updated or unchanged, 2 usage, 3 refused (no such customer, or archived), 4 one or more customers failed or refused.
 */
public final class MigrateCustomersCommand {
    public static final int OK = 0;
    public static final int USAGE = 2;
    public static final int REFUSED = 3;
    public static final int FAILED = 4;

    static final String ACTION = CustomerMigrator.ACTION;
    private static final Set<CustomerStatus> BY_DEFAULT = Set.of(CustomerStatus.ACTIVE, CustomerStatus.MIGRATION_FAILED);
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{1,38}[a-z0-9]");
    private static final String USAGE_TEXT = """
            Usage: MigrateCustomersCommand [--customer SLUG] [--dry-run]
            Platform database from APP_TENANCY_PLATFORM_URL, APP_TENANCY_PLATFORM_USERNAME, APP_TENANCY_PLATFORM_PASSWORD;
            each customer's migration login from its secrets (SECRET_<NAME> in the environment).""";

    private final String platformUrl;
    private final String platformUsername;
    private final String platformPassword;
    private final SecretResolver secrets;
    private final PrintStream out;
    private final PrintStream err;
    private final Clock clock;
    private final String operator;
    private final List<String> extraLocations;

    public MigrateCustomersCommand(String platformUrl, String platformUsername, String platformPassword, SecretResolver secrets,
                                   PrintStream out, PrintStream err, Clock clock, String operator) {
        this(platformUrl, platformUsername, platformPassword, secrets, out, err, clock, operator, List.of());
    }

    /** Tests only: extra migration locations (a test-only migration); never reachable from the command line. */
    MigrateCustomersCommand(String platformUrl, String platformUsername, String platformPassword, SecretResolver secrets,
                            PrintStream out, PrintStream err, Clock clock, String operator, List<String> extraLocations) {
        this.platformUrl = platformUrl;
        this.platformUsername = platformUsername;
        this.platformPassword = platformPassword;
        this.secrets = secrets;
        this.out = out;
        this.err = err;
        this.clock = clock;
        this.operator = operator == null ? null : operator.substring(0, Math.min(100, operator.length()));
        this.extraLocations = List.copyOf(extraLocations);
    }

    public static void main(String[] args) {
        var env = System.getenv();
        if (blank(env.get("APP_TENANCY_PLATFORM_URL")) || blank(env.get("APP_TENANCY_PLATFORM_USERNAME"))
                || blank(env.get("APP_TENANCY_PLATFORM_PASSWORD"))) {
            System.err.println("Set APP_TENANCY_PLATFORM_URL, APP_TENANCY_PLATFORM_USERNAME and APP_TENANCY_PLATFORM_PASSWORD.");
            System.exit(USAGE);
        }
        SecretResolver secrets;
        try {
            secrets = SecretSources.source(env.get("APP_SECRETS_SOURCE")) == SecretSources.Source.KEY_VAULT
                    // AZ-1: both vaults (the migration logins are in the OPS vault), Key Vault only.
                    ? SecretSources.keyVault(env::get, true)
                    : fromEnvironment(env);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage() + ".");
            System.exit(USAGE);
            return;
        }
        System.exit(new MigrateCustomersCommand(env.get("APP_TENANCY_PLATFORM_URL"), env.get("APP_TENANCY_PLATFORM_USERNAME"),
                env.get("APP_TENANCY_PLATFORM_PASSWORD"), secrets, System.out, System.err, Clock.systemUTC(),
                System.getProperty("user.name")).run(args));
    }

    /**
     * Locally: SECRET_&lt;NAME&gt;, then (T3-2) the folders of APP_SECRETS_DIRECTORIES, where the provisioning worker
     * stores the logins of the customers it creates.
     */
    private static SecretResolver fromEnvironment(java.util.Map<String, String> env) {
        var files = new FileSecretResolver(FileSecretResolver.directories(env.get("APP_SECRETS_DIRECTORIES")));
        return name -> {
            var variable = SecretNames.environmentVariable(name);
            var value = env.get(variable);
            if (value != null && !value.isEmpty()) {
                return value;
            }
            return files.find(name).orElseThrow(() -> new MissingSecretException(name, "environment variable " + variable
                    + (files.directories().isEmpty() ? "" : ", or " + files.where(name))));
        };
    }

    /** Runs the command; returns the exit code. */
    public int run(String[] args) {
        String only = null;
        var dryRun = false;
        for (int i = 0; i < args.length; i++) {
            if ("--dry-run".equals(args[i])) {
                dryRun = true;
            } else if ("--customer".equals(args[i]) && i + 1 < args.length && only == null) {
                only = args[++i].trim();
                if (!SLUG.matcher(only).matches() || CustomerNames.isReserved(only)) {
                    return usage("--customer must be a customer's slug (3-40 lower-case letters, digits and hyphens).");
                }
            } else {
                return usage("Unknown option: " + args[i]);
            }
        }
        if (Pattern.compile("(?i)[;?&](user|username|password|pwd|uid)\\s*=").matcher(platformUrl).find()) {
            return usage("APP_TENANCY_PLATFORM_URL must not contain a user or password: use APP_TENANCY_PLATFORM_USERNAME and _PASSWORD.");
        }
        List<Customer> customers;
        JdbcTemplate platform;
        try {
            QuietFlyway.configure(platformUrl, platformUsername, platformPassword, PlatformDatabase.LOCATION).load().migrate();
            platform = new JdbcTemplate(new DriverManagerDataSource(platformUrl, platformUsername, platformPassword));
            var directory = new CustomerDirectory(platform, clock, Duration.ZERO);
            if (only != null) {
                var found = directory.findBySlug(only);
                if (found.isEmpty()) {
                    err.println("Refused: there is no customer " + only + ".");
                    return REFUSED;
                }
                if (found.get().status() == CustomerStatus.ARCHIVED) {
                    err.println("Refused: " + only + " is ARCHIVED; its database is not updated.");
                    return REFUSED;
                }
                customers = List.of(found.get());
            } else {
                customers = directory.listAll().stream().filter(c -> BY_DEFAULT.contains(c.status())).toList();
            }
        } catch (RuntimeException e) {
            err.println("Failed: the platform database: " + CustomerMigrator.oneLine(e));
            return FAILED;
        }
        if (customers.isEmpty()) {
            out.println("No customers to update.");
            return OK;
        }
        out.println(dryRun ? "Dry run: nothing is changed." : "Updating " + customers.size() + " customer database(s), one at a time.");
        var migrator = new CustomerMigrator(secrets, clock, operator, extraLocations);
        var results = new ArrayList<Result>();
        for (var customer : customers) {
            results.add(dryRun ? migrator.preview(customer) : migrator.migrate(platform, customer));
        }
        print(results);
        return results.stream().anyMatch(Result::notUpdated) ? FAILED : OK;
    }

    private void print(List<Result> results) {
        out.println(String.format(Locale.ROOT, "%-24s %-8s %-8s %-12s %8s", "Customer", "From", "To", "Result", "Time"));
        for (var r : results) {
            out.println(String.format(Locale.ROOT, "%-24s %-8s %-8s %-12s %6.1f s", r.slug(), r.from(), r.to(), r.outcome(),
                    r.took().toMillis() / 1000.0));
        }
        for (var r : results) {
            if (r.notUpdated()) {
                out.println(r.slug() + ": " + CustomerMigrator.cut(r.message(), 400));
            }
        }
        var failed = results.stream().filter(Result::notUpdated).count();
        out.println(failed == 0 ? "Done." : failed + " customer(s) not updated; fix the cause and run the command again.");
    }

    private int usage(String problem) {
        err.println(problem);
        err.println(USAGE_TEXT);
        return USAGE;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
