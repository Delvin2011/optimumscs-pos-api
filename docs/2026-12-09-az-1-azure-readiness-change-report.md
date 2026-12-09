# AZ-1 Azure readiness: change report

Branch `feature/az-1-azure-readiness`, from `feature/infrastructureUpdatesBE` at `0ff4431`. Six commits, one per item;
not pushed or merged, nothing deployed. The settings, vaults, probes and owner's steps are in
`docs/2026-12-09-azure-readiness.md`; this report records what changed and how it was checked.

## What it gives

The backend can run in Azure production behind Azure Front Door and Azure Container Apps, with its secrets in Azure Key
Vault and new customer databases in an Azure SQL elastic pool. Every new setting defaults to today's behaviour, so the
local stack is unchanged.

## Commits

| Item | Commit | Lines | Full suite |
|---|---|---|---|
| 1 Key Vault behind SecretResolver and SecretStore | `44a8503` | +810 −32 | 1,463 passed |
| 2 Trust Front Door by `X-Azure-FDID` | `19610a5` | +369 −27 | 1,470 passed |
| 3 `/health/live` for the probes | `fe10297` | +147 −17 | in the item 4 run |
| 4 CORS: the customer's own address | `af3beb1` | +220 −12 | 1,480 passed (with item 3) |
| 5 Elastic pool, Azure SQL logins and stored options | `52ebf28` | +175 −18 | 1,483 passed |
| 6 Docs | `4d8fcd8` | +160 −13 | docs only |

Lines added and removed (items 1 to 6): main +803 −95 (including `pom.xml` +38); tests +912 −5; docs +160 −13.

## check-all on the final commit

Commit `4d8fcd829c1ad4c366ab84fe09209582da4af34e` (plus 1 uncommitted change: the untracked plan file), 2026-12-09.

| Step | Result | Counts | Time |
|---|---|---|---|
| cross-customer tests | PASS | 93 tests, 0 failures, 0 errors, 0 skipped | 355 s |
| backend tests | PASS | 1483 tests, 0 failures, 0 errors, 0 skipped | 1 959 s |
| frontend lint | PASS | 0 errors, 0 warnings | 11 s |
| frontend types | PASS | 0 type errors | 7 s |
| frontend unit | PASS | 1621 passed of 1621 | 140 s |
| frontend build | PASS | | 48 s |
| frontend check:build | PASS | 744 files, no backend address | 1 s |
| frontend e2e | PASS | 6 skipped, 16 passed | 282 s |
| stack up | PASS | up in 152 s | 152 s |
| stack status | PASS | all good | 15 s |
| smoke | PASS | 25 of 25 checks | 136 s |
| stack frontend build | FAIL | 0.1.0-01da04f-dirty-mxfumehb | 0 s |
| frontend stack e2e | SKIP | the stack serves another frontend build | |

Overall: FAIL (11 passed, 1 failed, 1 skipped) in 52 min.

The failure is not from AZ-1. The frontend repo (branch `feature/infustructureUpdatesFE`, at `01da04f`) had two
uncommitted changes, a modified `.gitignore` and an untracked `2026-12-03-docs-capture.mjs`, so the stack's frontend
build is marked dirty and the frontend stack e2e was skipped. Once those are committed or set aside, a re-run of
check-all reaches both steps. Every step that tests this repo passed.

## Decisions (confirmed before the work)

- **Q1:** `JWT_SECRET`, `POS_OFFLINE_GRANTSIGNINGKEY`, `APP_TENANCY_PLATFORM_PASSWORD` and `PROVISIONING_SQL_PASSWORD`
  stay environment variables, filled by Container Apps from Key Vault references (AZ-2). No code change.
- **Q2:** on Azure SQL, logins are created with `PASSWORD` only (no `CHECK_POLICY` or `DEFAULT_DATABASE`). SQL Server
  keeps today's statement. The server type is read once from `SERVERPROPERTY('EngineEdition')`; 5 is Azure SQL.
- **Q3:** CORS always allows `https://` plus the customer's own trusted host. `CORS_ALLOWED_ORIGINS` is optional and
  empty in production; in front-door mode it may hold exact `https` origins only.
- **Q4:** azure-identity and azure-security-keyvault-secrets with the JDK HTTP client (Netty excluded); sign-in is
  `ManagedIdentityCredential` with the identity's client id.
- **Item 5 addition:** on Azure SQL every new customer's stored connection options end with
  `encrypt=true;trustServerCertificate=false;hostNameInCertificate=*.database.windows.net`, in place of any conflicting
  value. Locally the options are unchanged; tests check both.

Other decisions made in the work:

- Key-vault mode reads Key Vault only, with no environment or folder fallback.
- The web app refuses to start with an OPS vault configured; the jobs require one, different from the APP vault.
- Values are cached for 30 s by default (0 to 5 minutes); existence checks are never cached; a write clears the value.
- Without the Front Door id a request is 404 with an empty body, except the probe paths at the backend's own addresses.
- Start-up refuses a backend address that is the customers' base domain or under it.
- On Azure SQL the elastic pool is required, and an existing database must already be in that pool.

## Settings (production)

| Setting | Web app | Jobs |
|---|---|---|
| `APP_SECRETS_SOURCE` | `key-vault` | `key-vault` |
| `APP_SECRETS_APPVAULT` | `kv-pos-prod-app` | `kv-pos-prod-app` |
| `APP_SECRETS_OPSVAULT` | not set | `kv-pos-prod-ops` |
| `APP_SECRETS_CACHETTL` | `30s` (default) | `30s` |
| `AZURE_CLIENT_ID` | `id-pos-prod-app`'s client id | `id-pos-prod-jobs`'s client id |
| `APP_FORWARDED_TRUST`, `APP_FORWARDED_FRONTDOORID` | `front-door` and the profile's GUID | not needed |
| `APP_TENANCY_PLATFORMHOSTS` | `localhost,<app>.<env-domain>.<region>.azurecontainerapps.io` | not needed |
| `CORS_ALLOWED_ORIGINS` | empty | not needed |
| `PROVISIONING_ELASTIC_POOL` | not used | the pool's name |
| `PROVISIONING_SQL_OPTIONS` | not used | `encrypt=true;trustServerCertificate=false;hostNameInCertificate=*.database.windows.net` |

Probes: Container Apps' probes `GET /health/live` on port 8080 with the header `Host: localhost`; Front Door's probe
`GET /health/live`.

## One-time secrets

Created by the owner before the first deploy: generated, loaded with `az keyvault secret set --file`, never typed on a
command line.

| Secret | Vault |
|---|---|
| `jwt-secret`, `offline-grant-signing-key` (48 random bytes, Base64) | APP |
| `platform-db-password` | APP |
| `portal-entra-client-secret` | APP |
| `provisioner-db-login`, `provisioner-db-password` | OPS |
| `sql-admin-login`, `sql-admin-password` (emergency only) | OPS |

No secret value appears in any file, log, test output or this report.

## Files

Main, under `src/main/java/com/optimumscs/pos/`:

- `auth/`: `SameAddressCors` (new), `SecurityConfig`
- `auth/protection/`: `ClientIpResolver`, `LoginAttemptService`, `LoginBurstFilter`
- `common/`: `HealthController`, `HealthSecurityRules`
- `common/logging/`: `LoggingConfig`, `RequestContextFilter`
- `devices/`: `DeviceGate`, `DeviceResolutionFilter`, `DeviceService`
- `ops/`: `MigrateCustomersCommand`, `ProvisioningWorkerCommand`
- `provisioning/`: `DatabaseLogins`, `ProvisioningWorker`
- `tenancy/secrets/`: new `AzureKeyVault`, `KeyVaultSecrets`, `SecretSources`, `SecretsConfig`, `Vault`; changed
  `EnvironmentSecretResolver`, `SecretResolver`, `SecretStore`
- `tenancy/web/`: `CustomerResolutionConfig`, `CustomerResolutionFilter`

Also `pom.xml` and `src/main/resources/application.yaml`.

Tests, under `src/test/java/com/optimumscs/pos/`:

- New: `auth/CorsSameAddressIntegrationTests`, `auth/SameAddressCorsTest`, `common/HealthLiveTest`,
  `provisioning/AzureSqlProvisioningTest`, `tenancy/secrets/AzureKeyVaultTest`, `tenancy/secrets/KeyVaultSecretsTest`,
  `tenancy/secrets/SecretSourcesTest`, `tenancy/web/FrontDoorTrustIntegrationTests`
- Changed: `auth/protection/ClientIpResolverTest`, `common/logging/RequestContextFilterTest`,
  `ops/ProvisioningWorkerCommandTest`, `provisioning/ProvisioningWorkerIntegrationTests`,
  `tenancy/web/CustomerResolutionFilterTest`

Docs: `docs/2026-12-09-azure-readiness.md` (new); `docs/2026-11-24-platform-database.md` (sections 4, 7);
`docs/2026-11-25-customer-from-address.md` (section 8); `docs/2026-12-01-customer-management.md` (section 7); and this
report.

## Open items (AZ-2 and the release pipeline)

1. Make the Container App reachable only through Front Door (Private Link, or ingress limited to Front Door). The Front
   Door id is not a secret.
2. Confirm in the smoke test that Front Door overwrites a client-supplied `X-Azure-ClientIP`; if not, use the left-most
   `X-Forwarded-For` entry from Front Door.
3. Smoke-test Key Vault with the two identities: read, write, 403, 404 (that code has only run against fakes).
4. Smoke-test provisioning on Azure SQL: a database in the pool, the two logins, the encrypted stored options, and that
   `dbmanager` alone can create a database in the pool.
5. Keep SQL authentication on: the server must not be Entra-only.
6. Container Apps' probes need `Host: localhost`; the Container App's own address must be in
   `APP_TENANCY_PLATFORMHOSTS`.
7. Key Vault soft-delete: a deleted secret's name can't be reused until it is purged.
8. The portal session is held in memory: one web replica, or a shared session store before scaling out.
9. Production deploys only from `release`, with the owner's approval.
