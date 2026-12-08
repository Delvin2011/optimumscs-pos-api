package com.optimumscs.pos.tenancy.secrets;

import com.optimumscs.pos.tenancy.secrets.SecretStore.Audience;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AZ-1: Key Vault secrets against in-memory vaults (no Azure here): the APP vault then the OPS vault answer; the app
 * audience is written to the APP vault and the worker's to the OPS vault; a missing secret names the secret and the
 * vaults, never a value; a vault's failure names the secret, the vault and the status only; the brief cache; nothing
 * secret in the output.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyVaultSecretsTest {
    /** Not real secrets: they only have to be recognisable. */
    private static final String VALUE = "Test-Only-Value-a7d3";
    private static final String OTHER = "Test-Only-Value-5be0";

    private final FakeVault app = new FakeVault("kv-pos-prod-app");
    private final FakeVault ops = new FakeVault("kv-pos-prod-ops");
    private final AtomicLong nanos = new AtomicLong();

    @Test
    void reads_fromTheAppVault_thenTheOpsVault() {
        app.values.put("acme-db-password", VALUE);
        ops.values.put("acme-db-migration-password", OTHER);
        var jobs = secrets(ops, Duration.ZERO);
        assertThat(jobs.resolve("acme-db-password")).isEqualTo(VALUE);
        assertThat(jobs.resolve("acme-db-migration-password")).isEqualTo(OTHER);

        // The web app has the APP vault only: a migration login is missing there.
        var webApp = secrets(null, Duration.ZERO);
        assertThatThrownBy(() -> webApp.resolve("acme-db-migration-password"))
                .isInstanceOf(MissingSecretException.class)
                .hasMessage("Secret 'acme-db-migration-password' is not set (Key Vault kv-pos-prod-app)");
    }

    @Test
    void writes_goToTheAudiencesVault() {
        var jobs = secrets(ops, Duration.ZERO);
        jobs.put("acme-db-password", VALUE, Audience.APP);
        jobs.put("acme-db-migration-password", OTHER, Audience.WORKER);
        assertThat(app.values).containsOnly(Map.entry("acme-db-password", VALUE));
        assertThat(ops.values).containsOnly(Map.entry("acme-db-migration-password", OTHER));
        assertThat(jobs.exists("acme-db-password", Audience.APP)).isTrue();
        assertThat(jobs.exists("acme-db-password", Audience.WORKER)).isFalse();
        assertThat(jobs.exists("acme-db-migration-password", Audience.WORKER)).isTrue();

        var webApp = secrets(null, Duration.ZERO);
        assertThatThrownBy(() -> webApp.put("acme-db-migration-password", OTHER, Audience.WORKER))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(OTHER);
        assertThatThrownBy(() -> jobs.put("acme-db-password", "", Audience.APP)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> jobs.put("Acme_DB", VALUE, Audience.APP))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining(VALUE);
    }

    @Test
    void missingSecrets_andFailures_nameTheSecret_neverAValue(CapturedOutput output) {
        app.values.put("other-db-password", VALUE);
        var jobs = secrets(ops, Duration.ZERO);
        assertThatThrownBy(() -> jobs.resolve("acme-db-password"))
                .isInstanceOf(MissingSecretException.class)
                .hasMessage("Secret 'acme-db-password' is not set (Key Vault kv-pos-prod-app or kv-pos-prod-ops)");

        app.failure = new IllegalStateException("Secret 'other-db-password' couldn't be read in Key Vault kv-pos-prod-app (HTTP 403)");
        assertThatThrownBy(() -> jobs.resolve("other-db-password"))
                .hasMessage("Secret 'other-db-password' couldn't be read in Key Vault kv-pos-prod-app (HTTP 403)");
        assertThat(output.getAll()).doesNotContain(VALUE);
    }

    @Test
    void aValue_isKeptForTheCacheTimeAtMost_andDroppedWhenStored() {
        app.values.put("acme-db-password", VALUE);
        var cached = secrets(ops, Duration.ofSeconds(30));
        assertThat(cached.resolve("acme-db-password")).isEqualTo(VALUE);
        assertThat(cached.resolve("acme-db-password")).isEqualTo(VALUE);
        assertThat(app.reads).isEqualTo(1);

        // Rotated in the vault: the old value is kept until the cache time has passed, then read afresh.
        app.values.put("acme-db-password", OTHER);
        nanos.addAndGet(Duration.ofSeconds(29).toNanos());
        assertThat(cached.resolve("acme-db-password")).isEqualTo(VALUE);
        nanos.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThat(cached.resolve("acme-db-password")).isEqualTo(OTHER);
        assertThat(app.reads).isEqualTo(2);

        // Stored through the store: read afresh at once.
        cached.put("acme-db-password", VALUE, Audience.APP);
        assertThat(cached.resolve("acme-db-password")).isEqualTo(VALUE);
        assertThat(app.reads).isEqualTo(3);

        // Existence is always asked of the vault; with no cache time every read is.
        cached.exists("acme-db-password", Audience.APP);
        assertThat(app.reads).isEqualTo(4);
        var uncached = secrets(ops, Duration.ZERO);
        uncached.resolve("acme-db-password");
        uncached.resolve("acme-db-password");
        assertThat(app.reads).isEqualTo(6);
    }

    private KeyVaultSecrets secrets(Vault opsVault, Duration cacheTime) {
        return new KeyVaultSecrets(app, opsVault, cacheTime, nanos::get);
    }

    /** An in-memory vault that counts its reads and can be made to fail. */
    static final class FakeVault implements Vault {
        final Map<String, String> values = new HashMap<>();
        final String name;
        int reads;
        RuntimeException failure;

        FakeVault(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Optional<String> get(String secretName) {
            reads++;
            if (failure != null) {
                throw failure;
            }
            return Optional.ofNullable(values.get(secretName));
        }

        @Override
        public void set(String secretName, String value) {
            values.put(secretName, value);
        }
    }
}
