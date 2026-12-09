package com.optimumscs.pos.tenancy.secrets;

/**
 * T1-1: turns a secret's NAME (as the platform database stores it, e.g. "acme-db-password") into its value.
 * The platform database never holds a value. Locally the environment ({@link EnvironmentSecretResolver}); in Azure
 * Key Vault ({@link KeyVaultSecrets}, AZ-1), with the same names; chosen by APP_SECRETS_SOURCE ({@link SecretSources}).
 *
 * <p>Callers use the value at once and keep no reference to it; nothing here logs a value, and only
 * {@link KeyVaultSecrets} keeps one, for a few seconds (APP_SECRETS_CACHETTL).
 */
public interface SecretResolver {

    /**
     * The secret's value.
     *
     * @throws MissingSecretException naming the secret (never a value) when there is none
     * @throws IllegalArgumentException when the name doesn't follow {@link SecretNames#PATTERN}
     */
    String resolve(String secretName);
}
