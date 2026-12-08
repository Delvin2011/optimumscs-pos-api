package com.optimumscs.pos.tenancy.secrets;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * AZ-1: the web app's {@link SecretResolver}, chosen by {@code app.secrets.source} (APP_SECRETS_SOURCE):
 * {@link EnvironmentSecretResolver} by default (locally, unchanged), or {@link KeyVaultSecrets} with the APP vault only.
 * A wrong setting stops start-up, named (never a secret's value).
 */
@Configuration(proxyBeanMethods = false)
public class SecretsConfig {

    @Bean
    public SecretResolver secretResolver(Environment environment) {
        return switch (SecretSources.source(environment.getProperty("app.secrets.source"))) {
            case ENVIRONMENT -> new EnvironmentSecretResolver(environment);
            case KEY_VAULT -> SecretSources.keyVault(name -> environment.getProperty(property(name)), false);
        };
    }

    /** APP_SECRETS_APPVAULT → app.secrets.app-vault; AZURE_CLIENT_ID stays as it is (the Azure SDK's own name). */
    static String property(String variable) {
        return switch (variable) {
            case "APP_SECRETS_APPVAULT" -> "app.secrets.app-vault";
            case "APP_SECRETS_OPSVAULT" -> "app.secrets.ops-vault";
            case "APP_SECRETS_CACHETTL" -> "app.secrets.cache-ttl";
            default -> variable;
        };
    }
}
