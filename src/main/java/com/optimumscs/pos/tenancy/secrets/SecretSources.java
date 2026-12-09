package com.optimumscs.pos.tenancy.secrets;

import com.github.benmanes.caffeine.cache.Ticker;
import org.springframework.boot.convert.DurationStyle;

import java.time.Duration;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * AZ-1: where secrets come from, chosen by APP_SECRETS_SOURCE ({@code app.secrets.source}), for the web app
 * ({@link SecretsConfig}) and the jobs (the provisioning worker, the migration command) alike:
 * <ul>
 *   <li>{@code environment} (the default; locally): SECRET_&lt;NAME&gt;, then the secret folders, as before;</li>
 *   <li>{@code key-vault} (Azure): {@link KeyVaultSecrets} only, with the APP vault (APP_SECRETS_APPVAULT), the OPS vault
 *       for the jobs (APP_SECRETS_OPSVAULT), the cache time (APP_SECRETS_CACHETTL, 30s) and the managed identity's
 *       client id (AZURE_CLIENT_ID).</li>
 * </ul>
 * A setting that is wrong is named in an IllegalArgumentException, with its value only when it isn't secret.
 */
public final class SecretSources {
    public enum Source { ENVIRONMENT, KEY_VAULT }

    public static final Duration DEFAULT_CACHE_TIME = Duration.ofSeconds(30);
    public static final Duration MAX_CACHE_TIME = Duration.ofMinutes(5);
    /** Key Vault's rule: 3-24 letters, digits and single hyphens, a letter first, no hyphen last (kept lower case). */
    static final Pattern VAULT_NAME = Pattern.compile("(?=.{3,24}$)[a-z](-?[a-z0-9])+");

    private SecretSources() {
    }

    /** APP_SECRETS_SOURCE: blank is {@code environment}. */
    public static Source source(String setting) {
        if (setting == null || setting.isBlank()) {
            return Source.ENVIRONMENT;
        }
        return switch (setting.trim().toLowerCase(Locale.ROOT)) {
            case "environment" -> Source.ENVIRONMENT;
            case "key-vault" -> Source.KEY_VAULT;
            default -> throw new IllegalArgumentException("APP_SECRETS_SOURCE must be environment or key-vault, not '" + setting.trim() + "'");
        };
    }

    /**
     * Key Vault secrets from the settings (each looked up by its environment variable's name).
     *
     * @param withOpsVault true for the jobs (the OPS vault is then required), false for the web app (then refused)
     */
    public static KeyVaultSecrets keyVault(Function<String, String> settings, boolean withOpsVault) {
        return keyVault(settings, withOpsVault, name -> AzureKeyVault.connect(name, settings.apply("AZURE_CLIENT_ID")), Ticker.systemTicker());
    }

    static KeyVaultSecrets keyVault(Function<String, String> settings, boolean withOpsVault, Function<String, Vault> connect,
                                    Ticker ticker) {
        var app = vaultName(settings, "APP_SECRETS_APPVAULT");
        if (app == null) {
            throw new IllegalArgumentException("APP_SECRETS_APPVAULT is not set (APP_SECRETS_SOURCE=key-vault)");
        }
        var ops = vaultName(settings, "APP_SECRETS_OPSVAULT");
        if (withOpsVault && ops == null) {
            throw new IllegalArgumentException("APP_SECRETS_OPSVAULT is not set: the jobs need the OPS vault");
        }
        if (!withOpsVault && ops != null) {
            throw new IllegalArgumentException("APP_SECRETS_OPSVAULT is for the jobs only: the web app is given the APP vault alone");
        }
        if (ops != null && ops.equals(app)) {
            throw new IllegalArgumentException("APP_SECRETS_APPVAULT and APP_SECRETS_OPSVAULT must be two different vaults");
        }
        return new KeyVaultSecrets(connect.apply(app), ops == null ? null : connect.apply(ops),
                cacheTime(settings.apply("APP_SECRETS_CACHETTL")), ticker);
    }

    static Duration cacheTime(String setting) {
        if (setting == null || setting.isBlank()) {
            return DEFAULT_CACHE_TIME;
        }
        Duration time;
        try {
            time = DurationStyle.detectAndParse(setting.trim());
        } catch (IllegalArgumentException e) {
            time = null;
        }
        if (time == null || time.isNegative() || time.compareTo(MAX_CACHE_TIME) > 0) {
            throw new IllegalArgumentException("APP_SECRETS_CACHETTL must be a duration from 0s to 5m, not '" + setting.trim() + "'");
        }
        return time;
    }

    private static String vaultName(Function<String, String> settings, String name) {
        var value = settings.apply(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        var vault = value.trim().toLowerCase(Locale.ROOT);
        if (!VAULT_NAME.matcher(vault).matches()) {
            throw new IllegalArgumentException(name + " must be a Key Vault's name (3-24 letters, digits and single hyphens, "
                    + "e.g. kv-pos-prod-app), not '" + value.trim() + "'");
        }
        return vault;
    }
}
