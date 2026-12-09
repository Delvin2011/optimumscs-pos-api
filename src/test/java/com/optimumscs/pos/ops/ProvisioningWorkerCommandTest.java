package com.optimumscs.pos.ops;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T3-2: the worker command's settings, checked before anything connects: missing settings are named (never a value), an
 * unknown option or credentials in the options or the platform URL are refused, exit code 2. The worker itself:
 * ProvisioningWorkerIntegrationTests.
 */
class ProvisioningWorkerCommandTest {
    /** Not a real secret: it only has to be recognisable. */
    private static final String VALUE = "Test-Only-Value-c41e";

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void missingSettings_areNamed_withoutValues() {
        var env = complete();
        env.remove("PROVISIONING_SQL_PASSWORD");
        env.remove("PROVISIONING_SECRETS_WORKER");
        assertThat(run(env)).isEqualTo(ProvisioningWorkerCommand.USAGE);
        assertThat(err()).contains("Not set: PROVISIONING_SQL_PASSWORD, PROVISIONING_SECRETS_WORKER.").doesNotContain(VALUE);
    }

    @Test
    void credentialsInTheUrlOrOptions_anUnknownOption_andBadNumbers_areRefused() {
        var withUser = complete();
        withUser.put("APP_TENANCY_PLATFORM_URL", "jdbc:sqlserver://sql:1433;databaseName=pos_platform;password=" + VALUE);
        assertThat(run(withUser)).isEqualTo(ProvisioningWorkerCommand.USAGE);
        var withSecret = complete();
        withSecret.put("PROVISIONING_SQL_OPTIONS", "encrypt=true;user=sa");
        assertThat(run(withSecret)).isEqualTo(ProvisioningWorkerCommand.USAGE);
        var badPort = complete();
        badPort.put("PROVISIONING_SQL_PORT", "port");
        assertThat(run(badPort)).isEqualTo(ProvisioningWorkerCommand.USAGE);
        var badServer = complete();
        badServer.put("PROVISIONING_SQL_SERVER", "sql;user=sa");
        assertThat(run(badServer)).isEqualTo(ProvisioningWorkerCommand.USAGE);
        var badPool = complete();
        badPool.put("PROVISIONING_ELASTIC_POOL", "ep-pos]; DROP DATABASE x");
        assertThat(run(badPool)).isEqualTo(ProvisioningWorkerCommand.USAGE);
        assertThat(err()).contains("PROVISIONING_ELASTIC_POOL an elastic pool's name");
        assertThat(ProvisioningWorkerCommand.run(new String[]{"--forever"}, complete(), print(out), print(err)))
                .isEqualTo(ProvisioningWorkerCommand.USAGE);
        assertThat(out() + err()).doesNotContain(VALUE);
    }

    @Test
    void inKeyVaultMode_theTwoVaultsReplaceTheFolders_andWrongVaultsAreNamed() {
        var env = complete();
        env.remove("PROVISIONING_SECRETS_APP");
        env.remove("PROVISIONING_SECRETS_WORKER");
        env.put("APP_SECRETS_SOURCE", "key-vault");
        assertThat(run(env)).isEqualTo(ProvisioningWorkerCommand.USAGE);
        assertThat(err()).contains("Not set: APP_SECRETS_APPVAULT, APP_SECRETS_OPSVAULT.");

        env.put("APP_SECRETS_APPVAULT", "kv-pos-prod-app");
        env.put("APP_SECRETS_OPSVAULT", "kv-pos-prod-app");
        assertThat(run(env)).isEqualTo(ProvisioningWorkerCommand.USAGE);
        assertThat(err()).contains("must be two different vaults");

        env.put("APP_SECRETS_SOURCE", "vault");
        assertThat(run(env)).isEqualTo(ProvisioningWorkerCommand.USAGE);
        assertThat(err()).contains("APP_SECRETS_SOURCE must be environment or key-vault");
        assertThat(out() + err()).doesNotContain(VALUE);
    }

    private int run(Map<String, String> env) {
        return ProvisioningWorkerCommand.run(new String[]{"--once"}, env, print(out), print(err));
    }

    private static Map<String, String> complete() {
        var env = new HashMap<String, String>();
        env.put("APP_TENANCY_PLATFORM_URL", "jdbc:sqlserver://sql:1433;databaseName=pos_platform");
        env.put("APP_TENANCY_PLATFORM_USERNAME", "pos_platform");
        env.put("APP_TENANCY_PLATFORM_PASSWORD", VALUE);
        env.put("PROVISIONING_SQL_SERVER", "sql");
        env.put("PROVISIONING_SQL_USERNAME", "pos_provisioner");
        env.put("PROVISIONING_SQL_PASSWORD", VALUE);
        env.put("PROVISIONING_SECRETS_APP", "/secrets/app");
        env.put("PROVISIONING_SECRETS_WORKER", "/secrets/worker");
        return env;
    }

    private static PrintStream print(ByteArrayOutputStream stream) {
        return new PrintStream(stream, true, StandardCharsets.UTF_8);
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
