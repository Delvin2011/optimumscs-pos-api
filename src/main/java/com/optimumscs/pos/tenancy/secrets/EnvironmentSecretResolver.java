package com.optimumscs.pos.tenancy.secrets;

import org.springframework.core.env.Environment;

/**
 * T1-1: secrets from the environment ({@link SecretNames#environmentVariable}): real environment variables, or the
 * .env file locally (devstack/stack.env reaches the backend container as environment variables). Each call reads the
 * value afresh and returns it; nothing is cached, logged or put in an exception. AZ-1: the web app's resolver unless
 * APP_SECRETS_SOURCE=key-vault ({@link SecretsConfig}; in Azure {@link KeyVaultSecrets}).
 *
 * <p>T3-2: a secret not in the environment is then looked for in the folders of {@code app.secrets.directories}
 * (APP_SECRETS_DIRECTORIES, comma-separated; none by default), where the provisioning worker stores the logins it creates
 * ({@link FileSecretStore}). The web app is given the app folder only, never the worker's.
 */
public class EnvironmentSecretResolver implements SecretResolver {
    private final Environment environment;
    private final FileSecretResolver files;

    public EnvironmentSecretResolver(Environment environment) {
        this.environment = environment;
        this.files = new FileSecretResolver(FileSecretResolver.directories(environment.getProperty("app.secrets.directories")));
    }

    @Override
    public String resolve(String secretName) {
        var variable = SecretNames.environmentVariable(secretName);
        var value = environment.getProperty(variable);
        if (value != null && !value.isEmpty()) {
            return value;
        }
        if (files.directories().isEmpty()) {
            throw new MissingSecretException(secretName, "environment variable " + variable);
        }
        return files.find(secretName).orElseThrow(() ->
                new MissingSecretException(secretName, "environment variable " + variable + ", or " + files.where(secretName)));
    }
}
