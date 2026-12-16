package com.optimumscs.pos.provisioning;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedList;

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

    /*
     * The wait for a new database. Azure SQL's visibility can't be reproduced locally: DB_ID and DATABASEPROPERTYEX return
     * NULL for any database but the current one by engine design (not by permission), and every local image runs SQL
     * Server's engine, where they answer for any name. Hence a scripted sys.databases here; the real check is Azure SQL.
     */
    @Test
    void aDatabaseNotYetOnline_failsTheStage_afterTheAttempts() {
        var pauses = new int[1];
        assertThatThrownBy(() -> ProvisioningWorker.waitUntilOnline("pos_acme",
                () -> new ProvisioningWorker.DatabaseState("CREATING", null), 3, () -> pauses[0]++))
                .hasMessage("database pos_acme isn't online yet (CREATING); retry in a few minutes");
        assertThat(pauses[0]).isEqualTo(2);
    }

    @Test
    void aDatabaseVisibleOnlyAfterTheWait_isAdopted_withItsCollation() throws Exception {
        var seen = new LinkedList<>(Arrays.asList(null, null, new ProvisioningWorker.DatabaseState("ONLINE", null),
                new ProvisioningWorker.DatabaseState("ONLINE", "SQL_Latin1_General_CP1_CI_AS")));
        assertThat(ProvisioningWorker.waitUntilOnline("pos_acme", seen::poll, 10, () -> { }))
                .isEqualTo("SQL_Latin1_General_CP1_CI_AS");
        assertThat(seen).isEmpty();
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
