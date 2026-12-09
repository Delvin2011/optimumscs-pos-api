package com.optimumscs.pos.tenancy.secrets;

import com.azure.core.exception.HttpResponseException;
import com.azure.core.exception.ResourceNotFoundException;
import com.azure.core.http.jdk.httpclient.JdkHttpClientBuilder;
import com.azure.core.http.policy.HttpLogDetailLevel;
import com.azure.core.http.policy.HttpLogOptions;
import com.azure.identity.ManagedIdentityCredentialBuilder;
import com.azure.security.keyvault.secrets.SecretClient;
import com.azure.security.keyvault.secrets.SecretClientBuilder;

import java.util.Optional;

/**
 * AZ-1: a {@link Vault} in Azure Key Vault, signed in with the container's managed identity (the user-assigned identity
 * whose client id is given, or the system-assigned one when none is). No connection secret exists. The SDK's HTTP
 * logging is off. A failure names the secret, the vault and the HTTP status, never a value.
 */
final class AzureKeyVault implements Vault {
    private final String name;
    private final SecretClient client;

    AzureKeyVault(String name, SecretClient client) {
        this.name = name;
        this.client = client;
    }

    /** Builds the client; nothing is fetched until the first secret is read. */
    static AzureKeyVault connect(String vaultName, String managedIdentityClientId) {
        var credential = new ManagedIdentityCredentialBuilder();
        if (managedIdentityClientId != null && !managedIdentityClientId.isBlank()) {
            credential.clientId(managedIdentityClientId.trim());
        }
        var client = new SecretClientBuilder()
                .vaultUrl("https://" + vaultName + ".vault.azure.net")
                .credential(credential.build())
                .httpClient(new JdkHttpClientBuilder().build())
                .httpLogOptions(new HttpLogOptions().setLogLevel(HttpLogDetailLevel.NONE))
                .buildClient();
        return new AzureKeyVault(vaultName, client);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Optional<String> get(String secretName) {
        try {
            var value = client.getSecret(secretName).getValue();
            return value == null || value.isEmpty() ? Optional.empty() : Optional.of(value);
        } catch (ResourceNotFoundException e) {
            return Optional.empty();
        } catch (HttpResponseException e) {
            throw failed("read", secretName, e);
        }
    }

    @Override
    public void set(String secretName, String value) {
        try {
            client.setSecret(secretName, value);
        } catch (HttpResponseException e) {
            throw failed("stored", secretName, e);
        }
    }

    /** The status only: the response's own text is left out, and the request (which may hold a value) never appears. */
    private IllegalStateException failed(String verb, String secretName, HttpResponseException e) {
        var status = e.getResponse() == null ? "no response" : "HTTP " + e.getResponse().getStatusCode();
        return new IllegalStateException("Secret '" + secretName + "' couldn't be " + verb + " in Key Vault " + name + " (" + status + ")");
    }
}
