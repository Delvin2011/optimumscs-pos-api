package com.optimumscs.pos.ops;

import com.optimumscs.pos.provisioning.PlatformCustomers;
import com.optimumscs.pos.provisioning.QuietFlyway;
import com.optimumscs.pos.tenancy.CustomerNames;
import com.optimumscs.pos.tenancy.CustomerStatus;
import com.optimumscs.pos.tenancy.HostNames;
import com.optimumscs.pos.tenancy.PlatformDatabase;
import com.optimumscs.pos.tenancy.secrets.SecretNames;
import org.flywaydb.core.Flyway;

import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * T1-1: the operator's command for the platform database (docs/2026-11-24-platform-database.md): registers customers,
 * their addresses and where their databases are, and changes them. Run like NewDatabaseCommand and FirstAdminCommand:
 *
 * <pre>
 * java -cp app.jar -Dloader.main=com.optimumscs.pos.ops.TenantRegisterCommand \
 *      org.springframework.boot.loader.launch.PropertiesLauncher &lt;action&gt; [options]
 *
 *   migrate
 *   register --slug acme --name "Acme Foods" --host acme.pos.optimumscs.co.za [--host ...]
 *            --db-server sql-pos.database.windows.net [--db-port 1433] --db-name pos [--db-options "encrypt=true"]
 *            --login-secret acme-db-login --password-secret acme-db-password
 *            --built-from-baseline true|false [--collation SQL_Latin1_General_CP1_CI_AS] [--status ACTIVE]
 *            [--migration-login-secret acme-db-migration-login --migration-password-secret acme-db-migration-password]
 *   suspend --slug S          activate --slug S
 *   add-host --slug S --host H [--primary]          remove-host --slug S --host H
 *   show [--slug S]
 * </pre>
 *
 * <p>The platform database: APP_TENANCY_PLATFORM_URL (no credentials in it), APP_TENANCY_PLATFORM_USERNAME and
 * APP_TENANCY_PLATFORM_PASSWORD, from the environment only, never printed. Every action first applies the platform
 * migrations. register is declarative and idempotent: the hosts given are the customer's hosts (the first is the
 * primary), the same values again change nothing (UNCHANGED). A host or a database that belongs to another customer is
 * refused. Each change is one transaction under an application lock and records a provisioning_runs row; nothing
 * secret is printed or stored (only secret NAMES). T1-4: the migration login's secret names (used only by
 * MigrateCustomersCommand) are given together or not at all; left out, the stored ones are kept. T3-2: the changes
 * themselves are {@link PlatformCustomers}, which the portal and the provisioning worker call too.
 *
 * <p>Exit codes: 0 done (or unchanged), 2 usage, 3 refused, 4 failed.
 */
public final class TenantRegisterCommand {
    public static final int OK = 0;
    public static final int USAGE = 2;
    public static final int REFUSED = 3;
    public static final int FAILED = 4;

    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{1,38}[a-z0-9]");
    private static final Pattern SERVER = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    private static final Pattern COLLATION = Pattern.compile("[A-Za-z0-9_]{1,128}");
    private static final Pattern CREDENTIALS = Pattern.compile("(?i)password|pwd|user|uid\\s*=|secret");
    private static final String USAGE_TEXT = """
            Usage: TenantRegisterCommand <action> [options]
              migrate
              register --slug S --name "Name" --host H [--host H ...] --db-server S [--db-port 1433] --db-name D
                       [--db-options "encrypt=true"] --login-secret NAME --password-secret NAME
                       --built-from-baseline true|false [--collation C] [--status ACTIVE]
                       [--migration-login-secret NAME --migration-password-secret NAME]
              suspend --slug S | activate --slug S
              add-host --slug S --host H [--primary] | remove-host --slug S --host H
              show [--slug S]
            Platform database from APP_TENANCY_PLATFORM_URL, APP_TENANCY_PLATFORM_USERNAME, APP_TENANCY_PLATFORM_PASSWORD.""";

    private final String url;
    private final String username;
    private final String password;
    private final PrintStream out;
    private final PrintStream err;
    private final Clock clock;
    private final String operator;

    public TenantRegisterCommand(String url, String username, String password, PrintStream out, PrintStream err,
                                 Clock clock, String operator) {
        this.url = url;
        this.username = username;
        this.password = password;
        this.out = out;
        this.err = err;
        this.clock = clock;
        this.operator = operator == null ? null : operator.substring(0, Math.min(100, operator.length()));
    }

    public static void main(String[] args) {
        var env = System.getenv();
        var url = env.get("APP_TENANCY_PLATFORM_URL");
        if (url == null || url.isBlank() || blank(env.get("APP_TENANCY_PLATFORM_USERNAME"))
                || blank(env.get("APP_TENANCY_PLATFORM_PASSWORD"))) {
            System.err.println("Set APP_TENANCY_PLATFORM_URL, APP_TENANCY_PLATFORM_USERNAME and APP_TENANCY_PLATFORM_PASSWORD.");
            System.exit(USAGE);
        }
        var code = new TenantRegisterCommand(url, env.get("APP_TENANCY_PLATFORM_USERNAME"), env.get("APP_TENANCY_PLATFORM_PASSWORD"),
                System.out, System.err, Clock.systemUTC(), System.getProperty("user.name")).run(args);
        System.exit(code);
    }

    /** Runs the command; returns the exit code. */
    public int run(String[] args) {
        if (args.length == 0) {
            return usage("An action is required.");
        }
        var action = args[0];
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            return usage(e.getMessage());
        }
        if (Pattern.compile("(?i)[;?&](user|username|password|pwd|uid)\\s*=").matcher(url).find()) {
            return usage("APP_TENANCY_PLATFORM_URL must not contain a user or password: use APP_TENANCY_PLATFORM_USERNAME and _PASSWORD.");
        }
        try {
            switch (action) {
                case "migrate" -> {
                    options.allow();
                    return migrate();
                }
                case "register" -> {
                    var request = registration(options);
                    migrateQuietly();
                    return report(customers().register(request, operator));
                }
                case "suspend", "activate" -> {
                    options.allow("slug");
                    var slug = options.slug();
                    migrateQuietly();
                    var status = action.equals("suspend") ? CustomerStatus.SUSPENDED : CustomerStatus.ACTIVE;
                    return report(customers().setStatus(slug, status, action.toUpperCase(Locale.ROOT), operator));
                }
                case "add-host" -> {
                    options.allow("slug", "host", "primary");
                    var slug = options.slug();
                    var host = options.host();
                    var primary = options.flag("primary");
                    migrateQuietly();
                    return report(customers().addHost(slug, host, primary, operator));
                }
                case "remove-host" -> {
                    options.allow("slug", "host");
                    var slug = options.slug();
                    var host = options.host();
                    migrateQuietly();
                    return report(customers().removeHost(slug, host, operator));
                }
                case "show" -> {
                    options.allow("slug");
                    var slug = options.has("slug") ? options.slug() : null;
                    migrateQuietly();
                    return show(slug);
                }
                default -> {
                    return usage("Unknown action: " + action);
                }
            }
        } catch (IllegalArgumentException e) {
            return usage(e.getMessage());
        } catch (SQLException e) {
            // The driver's message can name the server but never the password.
            err.println("Failed: database error (SQL state " + e.getSQLState() + "): " + e.getMessage());
            return FAILED;
        } catch (RuntimeException e) {
            err.println("Failed: " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            return FAILED;
        }
    }

    // --- actions ---------------------------------------------------------------------------------------------------

    private int migrate() {
        var flyway = flyway();
        var result = flyway.migrate();
        // targetSchemaVersion is empty when nothing was applied; the history says where the database is.
        var current = flyway.info().current();
        out.println("Platform database at version " + (current == null ? "none" : current.getVersion().getVersion()) + ": "
                + result.migrationsExecuted + " migration(s) applied now.");
        return OK;
    }

    private void migrateQuietly() {
        flyway().migrate();
    }

    private Flyway flyway() {
        return QuietFlyway.configure(url, username, password, PlatformDatabase.LOCATION).load();
    }

    private PlatformCustomers customers() {
        return new PlatformCustomers(this::connect, clock);
    }

    /** Prints the outcome as before T3-2 and returns the exit code. */
    private int report(PlatformCustomers.Outcome outcome) {
        if (outcome.result() == PlatformCustomers.Result.REFUSED) {
            err.println("Refused: " + outcome.message() + ".");
            return REFUSED;
        }
        out.println((outcome.result() == PlatformCustomers.Result.UNCHANGED ? "Unchanged: " : "Done: ") + outcome.message() + ".");
        return OK;
    }

    private int show(String slug) throws SQLException {
        try (var c = connect()) {
            var tenants = slug == null
                    ? PlatformCustomers.queryRows(c, "SELECT id, slug, display_name, status FROM tenants ORDER BY slug")
                    : PlatformCustomers.queryRows(c, "SELECT id, slug, display_name, status FROM tenants WHERE slug = ?", slug);
            if (tenants.isEmpty()) {
                out.println(slug == null ? "No customers registered." : "No customer " + slug + ".");
                return slug == null ? OK : REFUSED;
            }
            for (var t : tenants) {
                var id = Long.parseLong(t.get(0));
                out.println(t.get(1) + "  " + t.get(3) + "  \"" + t.get(2) + "\"");
                for (var h : PlatformCustomers.queryRows(c, "SELECT host, CAST(CAST(is_primary AS int) AS varchar(1)) FROM tenant_hosts WHERE tenant_id = ? "
                        + "ORDER BY is_primary DESC, host", id)) {
                    out.println("  host      " + h.get(0) + ("1".equals(h.get(1)) ? "  (primary)" : ""));
                }
                var d = PlatformCustomers.queryRow(c, "SELECT server_host, CAST(server_port AS varchar(10)), database_name, ISNULL(connection_options, ''), "
                        + "login_secret_name, password_secret_name, CAST(CAST(built_from_baseline AS int) AS varchar(1)), expected_collation, "
                        + "ISNULL(last_migrated_version, '-'), ISNULL(migration_login_secret_name, ''), ISNULL(migration_password_secret_name, '') "
                        + "FROM tenant_databases WHERE tenant_id = ?", id);
                if (d == null) {
                    out.println("  database  (none registered)");
                } else {
                    out.println("  database  " + d.get(0) + ":" + d.get(1) + "/" + d.get(2) + (d.get(3).isEmpty() ? "" : "  options " + d.get(3)));
                    out.println("  secrets   login " + d.get(4) + ", password " + d.get(5) + "  (names only)");
                    out.println("  migration " + (d.get(9).isEmpty() ? "(no migration login registered)"
                            : "login " + d.get(9) + ", password " + d.get(10) + "  (names only)"));
                    out.println("  built     " + ("1".equals(d.get(6)) ? "from the baseline" : "with full history")
                            + ", collation " + d.get(7) + ", last migrated " + d.get(8));
                }
            }
            return OK;
        }
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, username, password);
    }

    private int usage(String message) {
        err.println(message);
        err.println(USAGE_TEXT);
        return USAGE;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    // --- options -----------------------------------------------------------------------------------------------------

    /** --name value pairs (--host may repeat; --primary is a flag). */
    private static final class Options {
        private final Map<String, List<String>> values = new HashMap<>();

        static Options parse(String[] args) {
            var options = new Options();
            for (var i = 1; i < args.length; i++) {
                var arg = args[i];
                if (!arg.startsWith("--") || arg.length() < 3) {
                    throw new IllegalArgumentException("Unexpected argument: " + arg);
                }
                var name = arg.substring(2);
                if (name.equals("primary")) {
                    options.values.computeIfAbsent(name, k -> new ArrayList<>()).add("true");
                    continue;
                }
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException(arg + " needs a value.");
                }
                options.values.computeIfAbsent(name, k -> new ArrayList<>()).add(args[++i]);
            }
            return options;
        }

        void allow(String... names) {
            var allowed = java.util.Set.of(names);
            for (var name : values.keySet()) {
                if (!allowed.contains(name)) {
                    throw new IllegalArgumentException("Unknown option for this action: --" + name);
                }
            }
        }

        boolean has(String name) {
            return values.containsKey(name);
        }

        boolean flag(String name) {
            return values.containsKey(name);
        }

        String one(String name) {
            var list = values.get(name);
            if (list == null || list.isEmpty() || list.get(0).isBlank()) {
                throw new IllegalArgumentException("--" + name + " is required.");
            }
            if (list.size() > 1) {
                throw new IllegalArgumentException("--" + name + " is given more than once.");
            }
            return list.get(0).trim();
        }

        String optional(String name, String fallback) {
            return has(name) ? one(name) : fallback;
        }

        List<String> all(String name) {
            return values.getOrDefault(name, List.of());
        }

        String slug() {
            var slug = one("slug");
            if (!SLUG.matcher(slug).matches()) {
                throw new IllegalArgumentException("--slug must be 3-40 lower-case letters, digits and hyphens, starting and ending with a letter or digit.");
            }
            if (CustomerNames.isReserved(slug)) {
                throw new IllegalArgumentException("--slug '" + slug + "' is reserved (" + String.join(", ", new java.util.TreeSet<>(CustomerNames.RESERVED)) + ").");
            }
            return slug;
        }

        String host() {
            var raw = one("host");
            return HostNames.normalise(raw).orElseThrow(() -> new IllegalArgumentException("Not a host name: " + raw));
        }
    }

    /** register's values, checked before anything connects. */
    private static PlatformCustomers.Registration registration(Options o) {
        o.allow("slug", "name", "host", "db-server", "db-port", "db-name", "db-options", "login-secret", "password-secret",
                "built-from-baseline", "collation", "status", "migration-login-secret", "migration-password-secret");
        var slug = o.slug();
        var name = o.one("name");
        if (name.length() > 200) {
            throw new IllegalArgumentException("--name is at most 200 characters.");
        }
        var hosts = new ArrayList<String>();
        for (var raw : o.all("host")) {
            var host = HostNames.normalise(raw).orElseThrow(() -> new IllegalArgumentException("Not a host name: " + raw));
            if (!hosts.contains(host)) {
                hosts.add(host);
            }
        }
        if (hosts.isEmpty()) {
            throw new IllegalArgumentException("At least one --host is required (the first is the primary).");
        }
        var server = o.one("db-server");
        if (!SERVER.matcher(server).matches()) {
            throw new IllegalArgumentException("--db-server must be a host name (no port, no credentials).");
        }
        int port;
        try {
            port = Integer.parseInt(o.optional("db-port", "1433"));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--db-port must be a number.");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("--db-port must be 1 to 65535.");
        }
        var dbName = o.one("db-name");
        if (dbName.length() > 128) {
            throw new IllegalArgumentException("--db-name is at most 128 characters.");
        }
        var options = o.has("db-options") ? o.one("db-options") : null;
        if (options != null && (options.length() > 500 || CREDENTIALS.matcher(options).find())) {
            throw new IllegalArgumentException("--db-options must not hold credentials (user, password, secret) and is at most 500 characters.");
        }
        var loginSecret = secretName(o.one("login-secret"), "--login-secret");
        var passwordSecret = secretName(o.one("password-secret"), "--password-secret");
        if (o.has("migration-login-secret") != o.has("migration-password-secret")) {
            throw new IllegalArgumentException("--migration-login-secret and --migration-password-secret go together.");
        }
        var migrationLoginSecret = o.has("migration-login-secret")
                ? secretName(o.one("migration-login-secret"), "--migration-login-secret") : null;
        var migrationPasswordSecret = o.has("migration-password-secret")
                ? secretName(o.one("migration-password-secret"), "--migration-password-secret") : null;
        var baseline = o.one("built-from-baseline").toLowerCase(Locale.ROOT);
        if (!baseline.equals("true") && !baseline.equals("false")) {
            throw new IllegalArgumentException("--built-from-baseline must be true or false.");
        }
        var collation = o.optional("collation", NewDatabaseCommand.DEFAULT_COLLATION);
        if (!COLLATION.matcher(collation).matches()) {
            throw new IllegalArgumentException("--collation must be a collation name.");
        }
        CustomerStatus status;
        try {
            status = CustomerStatus.valueOf(o.optional("status", "ACTIVE").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("--status must be one of PROVISIONING, ACTIVE, SUSPENDED, MIGRATION_FAILED, ARCHIVED.");
        }
        return new PlatformCustomers.Registration(slug, name, List.copyOf(hosts), server, port, dbName, options, loginSecret, passwordSecret,
                baseline.equals("true"), collation, status, migrationLoginSecret, migrationPasswordSecret);
    }

    private static String secretName(String name, String option) {
        if (!SecretNames.isValid(name)) {
            throw new IllegalArgumentException(option + " must be a secret NAME (lower-case letters and digits joined by "
                    + "single hyphens), never a value.");
        }
        return name;
    }
}
