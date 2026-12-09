package com.optimumscs.pos.provisioning;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AZ-1: what the worker sends and stores per server type. On Azure SQL: the database is created in the elastic pool, the
 * login has PASSWORD only, and the stored connection options are encrypted with the certificate checked. On SQL Server:
 * today's statements and the configured options, unchanged. The password here is made up for the test.
 */
class AzureSqlProvisioningTest {
    private static final String PASSWORD = "Test-Only-Pw-9f2c-aaaa";

    @Test
    void theDatabase_isCreatedInTheElasticPool_onAzureSqlOnly() {
        assertThat(ProvisioningWorker.createDatabase("pos_acme", "SQL_Latin1_General_CP1_CI_AS", null))
                .isEqualTo("CREATE DATABASE [pos_acme] COLLATE SQL_Latin1_General_CP1_CI_AS");
        assertThat(ProvisioningWorker.createDatabase("pos_acme", "SQL_Latin1_General_CP1_CI_AS", "ep-pos-prod"))
                .isEqualTo("CREATE DATABASE [pos_acme] COLLATE SQL_Latin1_General_CP1_CI_AS "
                        + "(SERVICE_OBJECTIVE = ELASTIC_POOL(name = [ep-pos-prod]))");
        assertThat(ProvisioningWorker.elasticPool(true, " ep-pos-prod ")).isEqualTo("ep-pos-prod");
        assertThat(ProvisioningWorker.elasticPool(false, "")).isNull();
        assertThatThrownBy(() -> ProvisioningWorker.elasticPool(true, null)).hasMessageContaining("PROVISIONING_ELASTIC_POOL must name");
        assertThatThrownBy(() -> ProvisioningWorker.elasticPool(false, "ep-pos-prod")).hasMessageContaining("isn't Azure SQL");
    }

    @Test
    void theLogin_hasPasswordOnly_onAzureSql_andTodaysOptions_onSqlServer() {
        var sqlServer = DatabaseLogins.createOrResetSql("pos_acme_app", PASSWORD, "pos_acme");
        assertThat(sqlServer).isEqualTo("IF SUSER_ID(N'pos_acme_app') IS NULL CREATE LOGIN [pos_acme_app] WITH PASSWORD = N'"
                + PASSWORD + "', CHECK_POLICY = ON, DEFAULT_DATABASE = [pos_acme]; ELSE ALTER LOGIN [pos_acme_app] WITH PASSWORD = N'"
                + PASSWORD + "';");
        // AZ-2: Azure SQL takes CREATE LOGIN only alone in its batch: one statement, chosen by whether the login exists.
        assertThat(DatabaseLogins.azureSqlLoginSql("pos_acme_app", PASSWORD, false))
                .isEqualTo("CREATE LOGIN [pos_acme_app] WITH PASSWORD = N'" + PASSWORD + "'");
        assertThat(DatabaseLogins.azureSqlLoginSql("pos_acme_app", PASSWORD, true))
                .isEqualTo("ALTER LOGIN [pos_acme_app] WITH PASSWORD = N'" + PASSWORD + "'");
        assertThatThrownBy(() -> DatabaseLogins.azureSqlLoginSql("pos_acme_app", "it's-quoted-1A", false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("it's");
        assertThatThrownBy(() -> DatabaseLogins.azureSqlLoginSql("Bad Login", PASSWORD, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theStoredOptions_areEncrypted_onAzureSql_andUnchanged_onSqlServer() {
        var required = "encrypt=true;trustServerCertificate=false;hostNameInCertificate=*.database.windows.net";
        assertThat(ProvisioningWorker.AZURE_SQL_OPTIONS).isEqualTo(required);
        // SQL Server (local): as configured.
        assertThat(ProvisioningWorker.storedOptions("encrypt=true;trustServerCertificate=true", false))
                .isEqualTo("encrypt=true;trustServerCertificate=true");
        assertThat(ProvisioningWorker.storedOptions(" ", false)).isNull();
        assertThat(ProvisioningWorker.storedOptions(null, false)).isNull();
        // Azure SQL: always the three, in place of any configured value; other options kept.
        assertThat(ProvisioningWorker.storedOptions(null, true)).isEqualTo(required);
        assertThat(ProvisioningWorker.storedOptions("encrypt=false; TrustServerCertificate = true;loginTimeout=30", true))
                .isEqualTo("loginTimeout=30;" + required);
        assertThat(ProvisioningWorker.storedOptions(required, true)).isEqualTo(required);
    }
}
