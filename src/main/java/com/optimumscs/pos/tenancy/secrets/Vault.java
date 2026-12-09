package com.optimumscs.pos.tenancy.secrets;

import java.util.Optional;

/**
 * AZ-1: one Azure Key Vault, as {@link KeyVaultSecrets} needs it. In Azure {@link AzureKeyVault}; in tests an in-memory
 * fake. Implementations log nothing, and no exception they throw holds a value.
 */
interface Vault {

    /** The vault's name, e.g. kv-pos-prod-app (for messages; not a secret). */
    String name();

    /** The secret's current value; empty when the vault has no such secret (or its value is empty). */
    Optional<String> get(String secretName);

    /** Stores the value as the secret's new current version. */
    void set(String secretName, String value);
}
