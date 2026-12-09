package com.optimumscs.pos.tenancy.secrets;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * AZ-1: secrets in Azure Key Vault (docs/2026-12-09-azure-readiness.md), behind {@link SecretResolver} and
 * {@link SecretStore}, under the same names as locally.
 * <ul>
 *   <li>The APP vault (kv-pos-prod-app): the customers' app logins and the web app's own secrets. Read by the web app
 *       and the jobs; written by the provisioning worker ({@link SecretStore.Audience#APP}).</li>
 *   <li>The OPS vault (kv-pos-prod-ops): the customers' migration logins and the operators' logins. Read and written
 *       by the jobs only ({@link SecretStore.Audience#WORKER}); the web app is never given it.</li>
 * </ul>
 * A name is looked up in the APP vault, then the OPS vault (when given): the first that has it answers. A value read is
 * kept for at most the cache time (none when zero), so a pool reconnecting doesn't call the vault each time; storing a
 * secret drops it at once; existence is always asked of the vault. Nothing is logged, and no message holds a value.
 */
public final class KeyVaultSecrets implements SecretResolver, SecretStore {
    private final Vault appVault;
    private final Vault opsVault;
    private final Cache<String, String> cache;

    KeyVaultSecrets(Vault appVault, Vault opsVault, Duration cacheTime, Ticker ticker) {
        this.appVault = appVault;
        this.opsVault = opsVault;
        this.cache = cacheTime.isZero() ? null
                : Caffeine.newBuilder().expireAfterWrite(cacheTime).maximumSize(10_000).ticker(ticker).build();
    }

    @Override
    public String resolve(String secretName) {
        SecretNames.require(secretName);
        if (cache != null) {
            var cached = cache.getIfPresent(secretName);
            if (cached != null) {
                return cached;
            }
        }
        for (var vault : vaults()) {
            var value = vault.get(secretName);
            if (value.isPresent()) {
                if (cache != null) {
                    cache.put(secretName, value.get());
                }
                return value.get();
            }
        }
        throw new MissingSecretException(secretName,
                "Key Vault " + vaults().stream().map(Vault::name).collect(Collectors.joining(" or ")));
    }

    @Override
    public void put(String secretName, String value, Audience audience) {
        SecretNames.require(secretName);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Secret '" + secretName + "': an empty value isn't stored");
        }
        vault(audience).set(secretName, value);
        if (cache != null) {
            cache.invalidate(secretName);
        }
    }

    @Override
    public boolean exists(String secretName, Audience audience) {
        SecretNames.require(secretName);
        return vault(audience).get(secretName).isPresent();
    }

    private Vault vault(Audience audience) {
        if (audience == Audience.APP) {
            return appVault;
        }
        if (opsVault == null) {
            throw new IllegalStateException("No OPS vault is given (APP_SECRETS_OPSVAULT): the worker's secrets can't be stored here");
        }
        return opsVault;
    }

    private List<Vault> vaults() {
        var vaults = new ArrayList<Vault>(2);
        vaults.add(appVault);
        if (opsVault != null) {
            vaults.add(opsVault);
        }
        return vaults;
    }
}
