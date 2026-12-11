-- AZ-2 one-off step, run once by the owner right after bootstrap-master.sql (docs/2026-12-09-azure-infrastructure.md,
-- step 9), connected to pos_platform on sql-optimumscs-pos-prod as a member of pos-sql-admins. The platform login owns the
-- platform database: the backend applies the platform migrations at start-up (docs/2026-11-24-platform-database.md).

CREATE USER [pos_platform] FOR LOGIN [pos_platform]
GO
ALTER ROLE db_owner ADD MEMBER [pos_platform]
GO
