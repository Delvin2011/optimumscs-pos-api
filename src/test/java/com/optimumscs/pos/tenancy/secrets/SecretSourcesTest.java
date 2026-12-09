package com.optimumscs.pos.tenancy.secrets;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AZ-1: the source of secrets is chosen by a setting. By default (locally) the environment and the folders, exactly as
 * before; key-vault gives the web app the APP vault only and the jobs both vaults; wrong settings are named.
 */
class SecretSourcesTest {
    /** Not a real secret: it only has to be recognisable. */
    private static final String VALUE = "Test-Only-Value-0f6e";

    @Test
    void theSource() {
        assertThat(SecretSources.source(null)).isEqualTo(SecretSources.Source.ENVIRONMENT);
        assertThat(SecretSources.source(" ")).isEqualTo(SecretSources.Source.ENVIRONMENT);
        assertThat(SecretSources.source("environment")).isEqualTo(SecretSources.Source.ENVIRONMENT);
        assertThat(SecretSources.source("Key-Vault")).isEqualTo(SecretSources.Source.KEY_VAULT);
        assertThatThrownBy(() -> SecretSources.source("vault")).hasMessageContaining("APP_SECRETS_SOURCE");
    }

    @Test
    void theWebApp_byDefault_readsTheEnvironmentAsBefore() {
        var resolver = new SecretsConfig().secretResolver(new MockEnvironment().withProperty("SECRET_ACME_DB_PASSWORD", VALUE));
        assertThat(resolver).isInstanceOf(EnvironmentSecretResolver.class);
        assertThat(resolver.resolve("acme-db-password")).isEqualTo(VALUE);
    }

    @Test
    void theWebApp_inKeyVaultMode_getsTheAppVaultOnly() {
        var environment = new MockEnvironment().withProperty("app.secrets.source", "key-vault")
                .withProperty("app.secrets.app-vault", "kv-pos-prod-app");
        // Builds the real Azure client (nothing is fetched until a secret is read).
        assertThat(new SecretsConfig().secretResolver(environment)).isInstanceOf(KeyVaultSecrets.class);

        environment.setProperty("app.secrets.ops-vault", "kv-pos-prod-ops");
        assertThatThrownBy(() -> new SecretsConfig().secretResolver(environment))
                .hasMessageContaining("APP_SECRETS_OPSVAULT is for the jobs only");
    }

    @Test
    void theJobs_needBothVaults_andWrongSettingsAreNamed() {
        var connected = new ArrayList<String>();
        var settings = new HashMap<>(Map.of("APP_SECRETS_APPVAULT", "kv-pos-prod-app", "APP_SECRETS_OPSVAULT", "KV-POS-PROD-OPS"));
        var secrets = SecretSources.keyVault(settings::get, true, name -> {
            connected.add(name);
            return new KeyVaultSecretsTest.FakeVault(name);
        }, () -> 0L);
        assertThat(secrets).isNotNull();
        assertThat(connected).containsExactly("kv-pos-prod-app", "kv-pos-prod-ops");

        for (var wrong : List.of(
                Map.of("APP_SECRETS_OPSVAULT", "kv-pos-prod-ops"),
                Map.of("APP_SECRETS_APPVAULT", "kv-pos-prod-app"),
                Map.of("APP_SECRETS_APPVAULT", "kv-pos-prod-app", "APP_SECRETS_OPSVAULT", "kv-pos-prod-app"),
                Map.of("APP_SECRETS_APPVAULT", "https://kv-pos-prod-app.vault.azure.net", "APP_SECRETS_OPSVAULT", "kv-pos-prod-ops"),
                Map.of("APP_SECRETS_APPVAULT", "kv--app", "APP_SECRETS_OPSVAULT", "kv-pos-prod-ops"),
                Map.of("APP_SECRETS_APPVAULT", "kv-pos-prod-app", "APP_SECRETS_OPSVAULT", "kv-pos-prod-ops", "APP_SECRETS_CACHETTL", "1h"))) {
            assertThatThrownBy(() -> SecretSources.keyVault(wrong::get, true, KeyVaultSecretsTest.FakeVault::new, () -> 0L))
                    .as(wrong.toString()).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("APP_SECRETS_");
        }
    }

    @Test
    void theCacheTime() {
        assertThat(SecretSources.cacheTime(null)).isEqualTo(Duration.ofSeconds(30));
        assertThat(SecretSources.cacheTime("0s")).isEqualTo(Duration.ZERO);
        assertThat(SecretSources.cacheTime("5m")).isEqualTo(Duration.ofMinutes(5));
        for (var wrong : List.of("6m", "-1s", "soon")) {
            assertThatThrownBy(() -> SecretSources.cacheTime(wrong)).hasMessageContaining("APP_SECRETS_CACHETTL");
        }
    }
}
