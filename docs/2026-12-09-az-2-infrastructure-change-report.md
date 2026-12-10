# AZ-2 Azure infrastructure (Bicep): change report

Branch `feature/az-2-infrastructure`, from `feature/infrastructureUpdatesBE` at `19fc934` (AZ-1 merged in). Not pushed
or merged; nothing deployed. The owner's steps, parameters, smoke tests, costs and UAT are in
`docs/2026-12-09-azure-infrastructure.md`; this report records what was built and how it was checked.

## What it gives

The canteen POS's production environment as Bicep in `infra/`: network, private SQL with an elastic pool, two Key
Vaults, two managed identities, a Container Apps environment with the backend, the frontend and two jobs, and Front
Door with the wildcard domain, all with the settings and Key Vault references from AZ-1's doc. UAT can reuse the
templates with its own parameter file.

## Commits

| Commit | What |
|---|---|
| `327cc51` | network: vnet, Container Apps and private endpoint subnets, SQL private DNS zone |
| `16e3d83` | identities `id-pos-<env>-app`, `id-pos-<env>-jobs` |
| `bfdd4f8` | Key Vaults: RBAC only, soft delete, purge protection, audit to law-pos |
| `f2720a4` | role assignments: vaults, registry, the release pipeline's on the apps and jobs |
| `ff573c2` | Azure SQL: private server, Entra admin group, SQL auth on, elastic pool, pos_platform, backups, auditing |
| `51c8600` | Container Apps: environment, backend, frontend, migration and provisioning jobs |
| `a4e5839` | Front Door: profile afd-pos, wildcard domain, origins, /api rewrite, routes |
| `87298d5` | `main.bicep` (two stages) and `prod.bicepparam` |
| `a8a03e0` | the one-off SQL step: the platform and provisioner logins |
| `a0eb927` | `docs/2026-12-09-azure-infrastructure.md` |
| `8c04723` | fix: `CREATE LOGIN` alone in its batch on Azure SQL (an AZ-1 bug) |

Lines added and removed: infra +1,474; docs +453 (before this report); main +21 −7; tests +9 −6.

## Checks

| Check | Result |
|---|---|
| `bicep build infra/main.bicep` (and so every module), Bicep CLI 0.49.2 (Microsoft's signed release) | No errors, no linter warnings |
| `bicep build-params infra/prod.bicepparam` | Builds |
| Secret scan of `infra/` and the docs | Clean: the only literals are ids (tenant, subscription, objects, built-in roles) and names |
| Provisioning tests after the fix (`AzureSqlProvisioningTest`, `ProvisioningWorker*`) | 12 passed, 0 failures, none skipped |
| Full backend suite after the fix | 1,483 tests, 0 failures, 0 errors, 0 skipped |
| what-if and deployment | Not run here (no access to the subscription): the owner runs them, doc steps 3 and 5 |

Still to come from the owner's run: deployment complete; both revisions running (placeholders); the domain Approved
with its certificate provisioned; `admin.` and `demo.pos.optimumscs.com` resolving via Front Door. After the first
release: the portal at `https://admin.pos.optimumscs.com`, Microsoft sign-in, `/api/portal/me` 401 when signed out, and
`/api/health` at a canteen's address.

## Decisions

Confirmed with the owner before the work:

- **Front Door Standard.** Both apps' ingress admits only Front Door's published ranges (`AzureFrontDoor.Backend`),
  fetched fresh on every run and refreshed monthly; the backend also checks our profile's `X-Azure-FDID` (AZ-1).
  Premium with Private Link (~USD 330 a month) was the alternative.
- **Key Vault:** public endpoint, Entra RBAC only; soft delete and purge protection; diagnostic logs to law-pos.
- **Front Door's health probes:** `/health/live` at the backend's own address; `/pos/login` at the frontend's.
- **Follow-up from the frontend's AZ-3 report:** `POS_FRONT_DOOR_ID` on `ca-pos-prod-frontend` is the same Front Door
  ID as the backend's `APP_FORWARDED_FRONTDOORID`, and the frontend origin group's probe moved from `/` to
  `/pos/login` (Front Door's probes don't carry the ID, so `/` would answer 404 once the frontend checks it).
- **Shared resource group:** `rs-pos-shared` (it holds the zone, the registry and law-pos); `afd-pos` goes there too.
  `rg-pos-shared` exists, is empty and isn't used.
- **Health checks:** `/api/health` at a canteen's address; `/api/portal/me` at `admin.` (401 when signed out).
  `/api/health` at `admin.` is 404 by design.
- **Production modes:** login protection `enforce`, device trust `required`, both parameters in `prod.bicepparam`.

Made in the work:

- **Two stages on the first run:** `foundation` (identities, vaults, their roles), then the owner creates the one-time
  secrets, then `full`. The SQL admin login and password are read from the OPS vault at deploy time, never in a file.
- **Values from the shell:** the stage, Front Door's ranges and the apps' current images are read from environment
  variables, so the parameter file holds no ranges, and an infrastructure run never puts an old image back.
- **Placeholders:** both apps run `mcr.microsoft.com/k8se/quickstart` (port 80, default probes) until the first
  release; real images get ports 8080 and 3000 and the `/health/live` probes. The jobs are created on the first run with
  a real backend image.
- **Front Door is two modules** (profile, then routes): the backend needs the Front Door ID, and the routes need the
  apps' addresses.
- **The release pipeline swaps images and starts the migration job; it never deploys templates.** Hence roles on the
  apps and jobs only.
- **The SQL logins** are created once by the owner with `infra/sql/bootstrap-master.sql` and `bootstrap-platform.sql`,
  through the break-glass way in; the values go from the vaults into environment variables, never typed.
- **Backups:** retention is per database in Azure SQL. The template sets `pos_platform`'s; canteen databases get theirs
  from a command the owner runs after creating canteens (doc section 6).
- **AZ-1 bug fixed:** Azure SQL takes `CREATE LOGIN` only alone in its batch, so AZ-1's `IF … CREATE LOGIN …; ELSE
  ALTER LOGIN …` would have failed every new canteen at the LOGINS stage. On Azure SQL the worker now asks whether the
  login exists and sends `CREATE LOGIN` or `ALTER LOGIN` alone; SQL Server keeps today's statement.

## Names

| Resource | Name | Resource group |
|---|---|---|
| Front Door profile, endpoint, domain | `afd-pos`, `pos-prod`, `*.pos.optimumscs.com` | rs-pos-shared |
| DNS records | `_dnsauth` (TXT), `*` (CNAME) in `pos.optimumscs.com` | rs-pos-shared |
| Virtual network, subnets | `vnet-pos-prod` 10.60.0.0/22; `snet-aca` /23, `snet-pe` /27 | rs-pos-prod |
| SQL server, pool, platform database | `sql-optimumscs-pos-prod`, `ep-pos-prod`, `pos_platform` | rs-pos-prod |
| Key Vaults | `kv-pos-prod-app`, `kv-pos-prod-ops` | rs-pos-prod |
| Identities | `id-pos-prod-app`, `id-pos-prod-jobs` | rs-pos-prod |
| Container Apps environment | `cae-pos-prod` | rs-pos-prod |
| Apps, jobs | `ca-pos-prod-backend`, `ca-pos-prod-frontend`; `caj-pos-prod-migrate`, `caj-pos-prod-provision` | rs-pos-prod |

## Role assignments

| Who | Role | Scope |
|---|---|---|
| id-pos-prod-app | Key Vault Secrets User | kv-pos-prod-app |
| id-pos-prod-app | AcrPull | optimumscspos |
| id-pos-prod-jobs | Key Vault Secrets Officer | kv-pos-prod-ops |
| id-pos-prod-jobs | Key Vault Secrets Officer | kv-pos-prod-app (writes new canteens' app logins) |
| id-pos-prod-jobs | AcrPull | optimumscspos |
| gh-pos-prod | Container Apps Contributor | the backend and frontend apps |
| gh-pos-prod | Container Apps Jobs Contributor | the two jobs |
| gh-pos-prod | AcrPush | optimumscspos |
| the owner | Key Vault Secrets Officer | both vaults |

## The owner's command list

Exact commands in `docs/2026-12-09-azure-infrastructure.md`, section 4:

0. Clone the repo (`release`) and select the subscription.
1. Check the existing resources (and membership of pos-sql-admins).
2. Fetch Front Door's ranges (every run).
3. Stage 1: what-if, then create.
4. Create the one-time secrets (APP: `jwt-secret`, `offline-grant-signing-key`, `platform-db-password`,
   `portal-entra-client-secret`; OPS: `sql-admin-login`, `sql-admin-password`, `provisioner-db-login`,
   `provisioner-db-password`).
5. Stage 2: what-if, then create (every later run too).
6. Check the domain is Approved and its certificate Provisioned.
7. `nslookup` `admin.` and `demo.pos.optimumscs.com`.
8. Add the portal's two Entra redirect URIs and the `auth_time` claim.
9. Create the two SQL logins (break-glass).
10. First release: one deployment run with the real images, then start the migration job.
11. Smoke tests (AZ-1 section 6): only Front Door reaches the apps; Key Vault with the two identities; a forged
    `X-Azure-ClientIP` isn't recorded; provisioning on Azure SQL.

## Monthly cost (estimates)

USD list prices; South Africa North is usually 10 to 25 % higher; check in the Azure pricing calculator.

| Part | Production |
|---|---|
| SQL elastic pool Standard 50 eDTU | ~110 |
| Weekly long-term backups (12 weeks) | ~2–5 |
| SQL private endpoint | ~8 |
| Backend (1 vCPU, 2 GiB, always on) | ~25–80 |
| Frontend (0.5 vCPU, 1 GiB, 1 to 2 replicas) | ~12–40 |
| Provision job (every minute) | ~25 |
| Migration job | <1 |
| Front Door Standard | ~35 + traffic ~2–5 |
| Key Vaults, private DNS zone | ~2 |
| Log Analytics (first 5 GB a month free) | ~0–10 |
| **Total** | **~220–310** |

UAT later: ~90–140 a month (it shares the Front Door profile, the registry and law-pos).

## Files

- `infra/main.bicep`, `infra/prod.bicepparam`
- `infra/modules/`: `network.bicep`, `identity.bicep`, `keyvault.bicep`, `access.bicep`, `registry-access.bicep`,
  `sql.bicep`, `containerapps.bicep`, `frontdoor-profile.bicep`, `frontdoor-routes.bicep`
- `infra/sql/bootstrap-master.sql`, `infra/sql/bootstrap-platform.sql`
- `docs/2026-12-09-azure-infrastructure.md`, and this report
- `src/main/java/com/optimumscs/pos/provisioning/DatabaseLogins.java`,
  `src/test/java/com/optimumscs/pos/provisioning/AzureSqlProvisioningTest.java` (the fix)

## Open items for the release pipeline (AZ-3)

1. **First release:** one extra deployment run with the real images (doc step 10). Afterwards the pipeline swaps images
   (`az containerapp update --image`, `az containerapp job update --image`) and starts `caj-pos-prod-migrate`, waiting
   for it to succeed before the new backend revision.
2. **Image names:** `pos-backend` and `pos-frontend` are assumed in the doc; the pipeline decides.
3. **Signing in:** gh-pos-prod with the GitHub `production` environment's federated credential; no secret.
4. **Backups for new canteens:** the owner's command (doc section 6); automating it would give the jobs' identity a
   role on the SQL server.
5. **Wildcard certificate renewal:** check the domain's status monthly; some report wildcard renewals needing
   re-validation. A Key Vault certificate is the fallback.
6. **Front Door's ranges:** refresh monthly (doc steps 2 and 5).
7. Production deploys only from `release`, with the owner's approval.
