# Azure readiness (AZ-1)

What the backend needs to run in Azure production: Azure Front Door in front of Azure Container Apps, secrets in Azure
Key Vault, customer databases in an Azure SQL elastic pool. AZ-1 is the app code only; AZ-2 builds the templates and
sets the values below. Locally nothing changes: every new setting defaults to today's behaviour.

Production names: base domain `pos.optimumscs.co.za`, customers at `<slug>.pos.optimumscs.co.za`, the portal at
`admin.pos.optimumscs.co.za`; vaults `kv-pos-prod-app` and `kv-pos-prod-ops`; identities `id-pos-prod-app` (the web
app) and `id-pos-prod-jobs` (the provisioning worker and the migration job).

## 1. Secrets in Key Vault

`APP_SECRETS_SOURCE=key-vault` puts `KeyVaultSecrets` behind the existing `SecretResolver` and `SecretStore`, with the
same secret names (they already fit Key Vault's rule). Key Vault only: no environment or folder fallback.

| Setting | Web app | Jobs |
|---|---|---|
| `APP_SECRETS_SOURCE` | `key-vault` | `key-vault` |
| `APP_SECRETS_APPVAULT` | `kv-pos-prod-app` | `kv-pos-prod-app` |
| `APP_SECRETS_OPSVAULT` | not set (start-up refuses it) | `kv-pos-prod-ops` (required; must differ from the APP vault) |
| `APP_SECRETS_CACHETTL` | `30s` (default; 0 to 5 minutes, 0 is no cache) | same |
| `AZURE_CLIENT_ID` | client id of `id-pos-prod-app` | client id of `id-pos-prod-jobs` |

- Vault names, not URLs (3 to 24 characters); the vault is `https://<name>.vault.azure.net`.
- Sign-in is `ManagedIdentityCredential` with that client id only; the SDK's HTTP logging is off.
- A secret is looked up in the APP vault, then (jobs) the OPS vault. A value is cached for the cache time; existence
  checks are never cached; writing a secret clears its cached value.
- The worker stores a new customer's app login in the APP vault and its migration login in the OPS vault. In key-vault
  mode it doesn't need `PROVISIONING_SECRETS_APP` or `_WORKER`.
- Errors name the secret, the vault and the HTTP status, never a value: `Secret 'acme-db-password' is not set (Key Vault
  app or ops)`.

**Which vault holds what** (AZ-2 sets the access: Key Vault RBAC, *Secrets User* to read, *Secrets Officer* to write)

| Vault | Secrets | Read | Write |
|---|---|---|---|
| `kv-pos-prod-app` | `<slug>-db-login`, `<slug>-db-password`; `portal-entra-client-secret`; `jwt-secret`, `offline-grant-signing-key`, `platform-db-password` | `id-pos-prod-app`, `id-pos-prod-jobs` | `id-pos-prod-jobs` |
| `kv-pos-prod-ops` | `<slug>-db-migration-login`, `<slug>-db-migration-password`; `provisioner-db-login`, `provisioner-db-password`; `sql-admin-login`, `sql-admin-password` | `id-pos-prod-jobs` | `id-pos-prod-jobs` |

**Start-up secrets stay environment variables**, filled by Container Apps from Key Vault references (AZ-2), no code
change: `JWT_SECRET` (`jwt-secret`), `POS_OFFLINE_GRANTSIGNINGKEY` (`offline-grant-signing-key`),
`APP_TENANCY_PLATFORM_PASSWORD` (`platform-db-password`), and for the worker `PROVISIONING_SQL_PASSWORD`
(`provisioner-db-password`).

**One-time secrets** the owner creates before the first deploy. Values are generated (PowerShell
`[System.Security.Cryptography.RandomNumberGenerator]`), written to a file and loaded with
`az keyvault secret set --vault-name <vault> --name <name> --file <file>`, then the file is deleted: never typed on a
command line, never pasted into a ticket.

| Secret | Vault | How |
|---|---|---|
| `jwt-secret`, `offline-grant-signing-key` | APP | 48 random bytes as Base64 |
| `platform-db-password` | APP | 32 random characters meeting SQL's password rules |
| `portal-entra-client-secret` | APP | From the Entra app registration |
| `provisioner-db-login`, `provisioner-db-password` | OPS | A login name; 32 random characters |
| `sql-admin-login`, `sql-admin-password` (emergency only) | OPS | A login name; 32 random characters |

Customer secrets (`<slug>-db-*`) are never created by hand: the worker makes them.

## 2. Trusting Front Door

| Setting | Value |
|---|---|
| `APP_FORWARDED_TRUST` | `front-door` (default `proxy-ips`: the trusted proxies' headers, as locally) |
| `APP_FORWARDED_FRONTDOORID` | The Front Door profile's id (a GUID; required in front-door mode) |
| `SECURITY_LOGINPROTECTION_TRUSTEDPROXIES` | empty (start-up refuses it in front-door mode) |

- A request is from our Front Door only when it carries exactly one `X-Azure-FDID` equal to that id. Only then is
  `X-Forwarded-Host` the customer's address and `X-Azure-ClientIP` the client's address (login protection, the burst
  limit, device trust, the request log).
- Any other request is **404 with an empty body**, whatever its host, except the probes' paths at the backend's own
  addresses (section 3).
- The id is not a secret: the Container App must be reachable only through Front Door (AZ-2: Private Link to an internal
  Container Apps environment, or ingress limited to Front Door's ranges).

## 3. Health and probes

| Path | Answers | Asks the database |
|---|---|---|
| `GET /health/live` | 200 `{"status":"UP",…}`, `no-store`, at the backend's own addresses only; 404 elsewhere | no |
| `GET /health` | Platform health at the backend's own addresses; the customer's health at a customer's address | yes |

`APP_TENANCY_PLATFORMHOSTS=localhost,<app>.<env-domain>.<region>.azurecontainerapps.io`. Start-up refuses an address
that is the base domain or under it.

| Probe | AZ-2 sets |
|---|---|
| Container Apps liveness, readiness, startup | `GET /health/live` on port 8080 with the header `Host: localhost` (by default the probe sends the pod's IP as the host, which is not a backend address) |
| Front Door health probe | `GET /health/live`; Front Door sends the Container App's own address as the host |

Neither probe carries the Front Door id; both are answered. `/health/live` has no request log line.

## 4. CORS

The request's own address is always allowed: `https://` plus the host the customer was found from (the trusted
`X-Forwarded-Host`, otherwise `Host`). Every customer, created at any time, is covered with no list, and a page at one
customer's address can't call another customer's API with credentials.

`CORS_ALLOWED_ORIGINS` is optional: **empty in production**. In front-door mode it may hold exact `https://` origins
only (start-up refuses a pattern or `http`). Locally it still holds `https://*.pos.localhost`. The portal is unchanged.

## 5. Customer databases on Azure SQL

The worker asks the server `SERVERPROPERTY('EngineEdition')`; 5 is Azure SQL Database.

| | Azure SQL | SQL Server (local) |
|---|---|---|
| New database | `CREATE DATABASE [pos_<slug>] COLLATE SQL_Latin1_General_CP1_CI_AS (SERVICE_OBJECTIVE = ELASTIC_POOL(name = [<pool>]))`; an existing one must be in that pool | As today |
| `PROVISIONING_ELASTIC_POOL` | Required: the pool's name | Not set (the stage fails if it is) |
| Logins | `CREATE LOGIN … WITH PASSWORD` only (Azure SQL takes neither `CHECK_POLICY` nor `DEFAULT_DATABASE`) | As today |
| Stored connection options (the app's and the migration job's connections to the customer) | Always end with `encrypt=true;trustServerCertificate=false;hostNameInCertificate=*.database.windows.net` | As configured |

Worker settings in Azure:

| Setting | Value |
|---|---|
| `PROVISIONING_SQL_SERVER` | `<server>.database.windows.net` |
| `PROVISIONING_SQL_OPTIONS` | `encrypt=true;trustServerCertificate=false;hostNameInCertificate=*.database.windows.net` |
| `PROVISIONING_SQL_USERNAME`, `PROVISIONING_SQL_PASSWORD` | The provisioner login (`provisioner-db-login`, `provisioner-db-password`) |
| `PROVISIONING_ELASTIC_POOL` | The pool's name |

**The provisioner's rights:** a SQL login in `master` that is a member of `dbmanager` (create databases) and
`loginmanager` (create logins). As the creator of each new database it is its `dbo`, which lets it add the two users.
The web app's identity and logins have neither role.

**SQL authentication stays on:** the logical server must not be Entra-only (`azureADOnlyAuthentication=false`), because
the app, the worker and the migration job sign in with SQL logins.

## 6. Open items for AZ-2

- Make the Container App reachable only through Front Door (section 2).
- Confirm in the smoke test that Front Door overwrites a client's own `X-Azure-ClientIP`; if not, use the left-most
  `X-Forwarded-For` entry from Front Door instead.
- Smoke-test the Key Vault adapter against real vaults with the two identities (read, write, 403, 404).
- Smoke-test provisioning on Azure SQL: a database in the pool, the two logins, the stored options; that `dbmanager`
  alone lets the provisioner create databases in the pool.
- Key Vault soft-delete: a deleted secret's name can't be reused until it is purged (T3 never deletes secrets).
- The portal session is held in memory: one web replica, or a shared session store before scaling out.
- Production deploys only from `release`, with the owner's approval.

## 7. Tests

`KeyVaultSecretsTest`, `AzureKeyVaultTest`, `SecretSourcesTest`, `ProvisioningWorkerCommandTest` (secrets);
`ClientIpResolverTest`, `CustomerResolutionFilterTest`, `FrontDoorTrustIntegrationTests` (Front Door, probes);
`HealthLiveTest`; `SameAddressCorsTest`, `CorsSameAddressIntegrationTests` (CORS); `AzureSqlProvisioningTest`,
`ProvisioningWorkerIntegrationTests` (the elastic pool, logins, stored options). None needs Azure.
