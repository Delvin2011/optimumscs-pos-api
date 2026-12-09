package com.optimumscs.pos.tenancy.secrets;

/**
 * T3-2: the writable counterpart of {@link SecretResolver}, used ONLY by the provisioning worker
 * (docs/2026-12-01-customer-management.md): it stores the passwords it generates for a new customer's database logins.
 * Locally {@link FileSecretStore} (git-ignored folders); in Azure {@link KeyVaultSecrets} (AZ-1: APP to the APP vault,
 * WORKER to the OPS vault), with the same names. Values stored here are read back through a {@link SecretResolver}
 * under the same names.
 *
 * <p>Nothing here logs, prints or returns a value.
 */
public interface SecretStore {

    /** Who may read a secret: the app (the customers' app logins) or only the worker (the migration logins). */
    enum Audience { APP, WORKER }

    /**
     * Stores the value under the name for that audience, replacing an earlier one.
     *
     * @throws IllegalArgumentException when the name doesn't follow {@link SecretNames#PATTERN}
     */
    void put(String secretName, String value, Audience audience);

    /** True when a value is stored under the name for that audience. */
    boolean exists(String secretName, Audience audience);
}
