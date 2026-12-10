-- AZ-2 one-off step, run once by the owner (docs/2026-12-09-azure-infrastructure.md, step 9), connected to master on
-- sql-optimumscs-pos-prod as a member of pos-sql-admins. Creates the platform login (used by the backend and the jobs) and the
-- provisioner login (used by the provisioning job: creates canteen databases and their logins).
--
-- The values come from environment variables the doc's commands fill from Key Vault; nothing is typed:
--   PLATFORM_DB_PASSWORD     kv-pos-prod-app / platform-db-password
--   PROVISIONER_DB_LOGIN     kv-pos-prod-ops / provisioner-db-login
--   PROVISIONER_DB_PASSWORD  kv-pos-prod-ops / provisioner-db-password
--
-- Azure SQL takes CREATE LOGIN only alone in its batch, hence a GO after each one. Run it once: on a second run the
-- logins already exist and those lines fail with "already exists", which changes nothing.

CREATE LOGIN [pos_platform] WITH PASSWORD = N'$(PLATFORM_DB_PASSWORD)'
GO

CREATE LOGIN [$(PROVISIONER_DB_LOGIN)] WITH PASSWORD = N'$(PROVISIONER_DB_PASSWORD)'
GO

-- The provisioner creates databases (dbmanager) and logins (loginmanager); it becomes dbo of each database it creates,
-- which lets it add that database's two users.
CREATE USER [$(PROVISIONER_DB_LOGIN)] FOR LOGIN [$(PROVISIONER_DB_LOGIN)]
GO
ALTER ROLE dbmanager ADD MEMBER [$(PROVISIONER_DB_LOGIN)]
ALTER ROLE loginmanager ADD MEMBER [$(PROVISIONER_DB_LOGIN)]
GO
