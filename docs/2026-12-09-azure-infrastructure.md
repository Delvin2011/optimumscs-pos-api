# Azure infrastructure (AZ-2)

The canteen POS in Azure, written as Bicep in `infra/`. Production first; UAT can reuse the same templates later with
its own parameter file (section 9). The settings, vaults and probes follow AZ-1's `docs/2026-12-09-azure-readiness.md`.

Nobody but the owner runs a deployment. Production deploys only from `release`, with the owner's approval. No secret
is in any template, parameter file or output: secrets live in the two Key Vaults, and the apps reach them by Key Vault
references.

## 1. What is created, and where

| Local stack | Azure | Resource group |
|---|---|---|
| Caddy | Front Door Standard `afd-pos`, endpoint `pos-prod`, domain `*.pos.optimumscs.co.za` | rs-pos-shared |
| `backend` | Container App `ca-pos-prod-backend` | rs-pos-prod |
| `frontend` | Container App `ca-pos-prod-frontend` | rs-pos-prod |
| `provisioner` | Container Apps job `caj-pos-prod-provision` (every minute) | rs-pos-prod |
| `up.ps1`'s customer update | Container Apps job `caj-pos-prod-migrate` (started by the release pipeline) | rs-pos-prod |
| `sql` | Azure SQL `sql-optimumscs-pos-prod`, elastic pool `ep-pos-prod`, `pos_platform` | rs-pos-prod |
| `.secrets`, `stack.env` | Key Vaults `kv-pos-prod-app`, `kv-pos-prod-ops` | rs-pos-prod |
| the Docker network | `vnet-pos-prod` | rs-pos-prod |

Already there and only referenced (never created or renamed): rs-pos-prod; rs-pos-shared with the DNS zone
`optimumscs.co.za` (the whole domain, delegated), the registry `optimumscspos` and the workspace `law-pos`; the Entra group pos-sql-admins; the
app registration "POS Vendor Portal"; the GitHub identity gh-pos-prod. (rg-pos-shared exists but is empty and unused.)

### The files

| File | Creates | Why |
|---|---|---|
| `infra/main.bicep` | Calls the modules in order, in two stages | One entry point per environment |
| `infra/prod.bicepparam` | Production's values (names, ids, sizes; no secrets) | One parameter file per environment |
| `modules/network.bicep` | `vnet-pos-prod` 10.60.0.0/22; `snet-aca` 10.60.0.0/23 (Container Apps; a workload-profiles environment needs at least a /27, a /23 leaves room); `snet-pe` 10.60.2.0/27 (private endpoints); private DNS zone `privatelink.database.windows.net` linked to the vnet | SQL is reached privately |
| `modules/identity.bicep` | `id-pos-prod-app` (the two apps), `id-pos-prod-jobs` (the two jobs) | Managed identities: no connection secrets |
| `modules/keyvault.bicep` | Both vaults: role-based access only, soft delete (90 days), purge protection, public endpoint, audit logs to `law-pos`; the OPS vault may be read by deployments (the SQL admin login) | AZ-1's two vaults |
| `modules/access.bicep` | The role assignments in rs-pos-prod (section 2) | |
| `modules/registry-access.bicep` | AcrPull and AcrPush on the registry | The registry is in another resource group |
| `modules/sql.bicep` | Server (public access off, Entra admin pos-sql-admins, SQL authentication on), private endpoint, pool Standard 50 eDTU / 50 GB (one database up to 50), `pos_platform` in the pool, backups 14 days + weekly kept 12 weeks, auditing to `law-pos` | |
| `modules/containerapps.bicep` | Environment `cae-pos-prod` (workload profiles, Consumption, in `snet-aca`, logs to `law-pos`), the two apps, the two jobs | |
| `modules/frontdoor-profile.bicep` | `afd-pos` Standard, origin timeout 240 s; outputs the Front Door ID | The backend needs the ID before the routes exist |
| `modules/frontdoor-routes.bicep` | Endpoint `pos-prod`; custom domain `*.pos.optimumscs.co.za` with an AFD managed certificate; the `_dnsauth.pos` TXT and `*.pos` CNAME records in the zone; origin groups; the `/api` rewrite; the routes | |
| `infra/sql/bootstrap-master.sql`, `bootstrap-platform.sql` | The logins `pos_platform` and the provisioner (step 9) | Bicep can't create SQL logins |

### Routing (as Caddy does locally)

- `https://<canteen or admin>.pos.optimumscs.co.za/api/*` goes to the backend with `/api` removed; nothing cached or
  compressed.
- Everything else goes to the frontend.
- HTTPS only; HTTP is redirected. Each app is reached at its own Container Apps address (the origin host header).
- Front Door's health probes: `GET /health/live` at the backend's own address (no database); `HEAD /pos/login` at
  the frontend's (Front Door's probes don't carry `X-Azure-FDID`, so the frontend's `/` would answer 404).

### Only Front Door reaches the apps

Front Door Standard can't use Private Link (that needs Premium). So:

1. Both apps' ingress admits only Front Door's published address ranges (service tag `AzureFrontDoor.Backend`).
2. Those ranges are shared by every Front Door in Azure, so the backend also refuses any request that doesn't carry
   **our** profile's id in `X-Azure-FDID` (AZ-1): 404 with an empty body. The frontend checks the same id: its
   `POS_FRONT_DOOR_ID` is the same Front Door ID as the backend's `APP_FORWARDED_FRONTDOORID`.

**Keeping the ranges current:** the deployment command fetches them fresh each time (step 2); the parameter file holds
none. Microsoft publishes changes weekly; re-run step 2 and step 5 once a month (about 5 minutes), and whenever Front
Door reports the backend unhealthy while the app itself is running.

### The apps' settings

Exactly AZ-1's doc, plus: `SPRING_PROFILES_ACTIVE=prod`, `COOKIE_PATHPREFIX=/api`, `POS_OFFLINE_ENABLED=true`,
`APP_CUSTOMERS_BASEDOMAIN=pos.optimumscs.co.za`, `APP_PORTAL_ENABLED=true`, `APP_PORTAL_HOSTS=admin.pos.optimumscs.co.za`,
`APP_PORTAL_BASEURL=https://admin.pos.optimumscs.co.za`, the portal's tenant and client ids, `APP_SSE_KEEPALIVEINTERVAL=25s`,
`LOGIN_PROTECTION_MODE=enforce`, `SECURITY_DEVICETRUST_MODE=required`. `CORS_ALLOWED_ORIGINS` is not set (AZ-1: a
customer's own address is always allowed). `APP_TENANCY_PLATFORMHOSTS` is `localhost` plus the backend's own Container
Apps address.

Key Vault references (versionless: a new secret version is picked up within 30 minutes, or at the next revision):

| Setting | Secret |
|---|---|
| `JWT_SECRET` (backend) | `kv-pos-prod-app/jwt-secret` |
| `POS_OFFLINE_GRANTSIGNINGKEY` (backend) | `kv-pos-prod-app/offline-grant-signing-key` |
| `APP_TENANCY_PLATFORM_PASSWORD` (backend, both jobs) | `kv-pos-prod-app/platform-db-password` |
| `PROVISIONING_SQL_USERNAME` (provision job) | `kv-pos-prod-ops/provisioner-db-login` |
| `PROVISIONING_SQL_PASSWORD` (provision job) | `kv-pos-prod-ops/provisioner-db-password` |

The backend reads `portal-entra-client-secret` and the canteens' database logins itself (`APP_SECRETS_SOURCE=key-vault`).

Probes (backend): startup, liveness and readiness on `GET /health/live`, port 8080, header `Host: localhost`.

**Production modes:** login protection `enforce` (sign-in attempts are blocked when a rule triggers) and device trust
`required` (a till's PIN sign-in is refused until an admin, after a password sign-in, registers that till's browser).
Both are parameters in `prod.bicepparam` (`loginProtectionMode`, `deviceTrustMode`).

### Placeholders until the first release

Until the first release both apps run Microsoft's public sample image (`mcr.microsoft.com/k8se/quickstart`), which
answers on port 80, so their revisions run. Real images get their real ports (8080, 3000) and the probes. The two jobs
are created on the first run with a real backend image.

## 2. Role assignments

| Who | Role | Scope |
|---|---|---|
| id-pos-prod-app | Key Vault Secrets User | kv-pos-prod-app |
| id-pos-prod-app | AcrPull | optimumscspos |
| id-pos-prod-jobs | Key Vault Secrets Officer | kv-pos-prod-ops |
| id-pos-prod-jobs | Key Vault Secrets Officer | kv-pos-prod-app (writes new canteens' app logins: the narrowest built-in role that can create secrets) |
| id-pos-prod-jobs | AcrPull | optimumscspos |
| gh-pos-prod | Container Apps Contributor | ca-pos-prod-backend, ca-pos-prod-frontend |
| gh-pos-prod | Container Apps Jobs Contributor | caj-pos-prod-migrate, caj-pos-prod-provision |
| gh-pos-prod | AcrPush | optimumscspos |
| the owner | Key Vault Secrets Officer | both vaults |

gh-pos-prod has nothing on the resource group as a whole: the release pipeline swaps images and starts the migration
job, and never deploys templates. Its roles could list an app's secrets, but the apps hold only Key Vault references.

## 3. Parameters (`prod.bicepparam`)

| Parameter | Production |
|---|---|
| `env`, `location` | `prod`, `southafricanorth` |
| `sharedResourceGroup` | `rs-pos-shared` |
| `tenantId`, `ownerObjectId`, `githubPrincipalId` | the tenant, the owner, gh-pos-prod |
| `sqlAdminsGroupName`, `sqlAdminsGroupObjectId` | `pos-sql-admins` and its id |
| `portalClientId` | POS Vendor Portal's client id |
| `registryName`, `workspaceName`, `zoneName`, `frontDoorProfileName` | `optimumscspos`, `law-pos`, `optimumscs.co.za`, `afd-pos` |
| `baseDomain`, `portalHost` | `pos.optimumscs.co.za`, `admin.pos.optimumscs.co.za` (both from `posDomain`, the base domain written once) |
| `vnetAddressPrefix`, `containerAppsSubnetPrefix`, `privateEndpointsSubnetPrefix` | `10.60.0.0/22`, `10.60.0.0/23`, `10.60.2.0/27` |
| `sqlServerName` | `sql-optimumscs-pos-prod` (globally unique; the doc's commands read it as `$SQL`) |
| `poolEdition`, `poolDtu`, `poolMaxSizeGb`, `perDatabaseMaxDtu` | `Standard`, `50`, `50`, `50` |
| `backupRetentionDays`, `longTermWeeklyRetention` | `14`, `P12W` |
| `backendCpu`/`Memory`, `frontendCpu`/`Memory`, `frontendMinReplicas`/`MaxReplicas` | `1.0`/`2Gi`, `0.5`/`1Gi`, `1`/`2` (the backend is always exactly 1: portal sessions are in memory) |
| `provisionSchedule` | `* * * * *` (every minute) |
| `loginProtectionMode`, `deviceTrustMode` | `enforce`, `required` |
| From the shell on each run | `POS_STAGE` (`foundation` once, then `full`), `AFD_RANGES`, `BACKEND_IMAGE`, `FRONTEND_IMAGE` |

## 4. The owner's steps

Everything runs in **Azure Cloud Shell, Bash** (portal, top bar, the `>_` button; choose Bash). Commands are copied
whole. Nothing asks you to type a secret on a command line.

**Prerequisites:** Subscription must be Pay-As-You-Go (Front Door isn't allowed on Free Trial).

### Step 0. Get the templates

```bash
git clone <the POS_BE repository URL> pos-be && cd pos-be && git checkout release
az account set --subscription fca24675-82ad-41b1-bad6-96797b8a80b1
SQL=$(sed -n "s/^param sqlServerName = '\([^']*\)'.*/\1/p" infra/prod.bicepparam); echo "$SQL"
```

The last line prints `sql-optimumscs-pos-prod`: the SQL server name, which the SQL commands below use as `$SQL`. In a
new Cloud Shell session, run the `cd pos-be` and `SQL=` lines again first.

### Step 1. Check the existing parts

```bash
az group show -n rs-pos-prod --query name -o tsv
az network dns zone show -g rs-pos-shared -n optimumscs.co.za --query name -o tsv
az acr show -g rs-pos-shared -n optimumscspos --query name -o tsv
az monitor log-analytics workspace show -g rs-pos-shared -n law-pos --query name -o tsv
az ad group show -g pos-sql-admins --query id -o tsv
az ad group member check -g pos-sql-admins --member-id 23d43ce2-7b15-429e-ae9c-dc342744b54b --query value -o tsv
az ad app show --id 1531bc98-c612-4c5e-bda2-6a2b6067d3f4 --query displayName -o tsv
az ad sp show --id fa38b23f-50d8-4f42-8ce1-5942300a442a --query displayName -o tsv
```

Each prints a name or id; the member check prints `true` (you must be in pos-sql-admins for step 9). If any prints an
error, stop: something the templates expect is missing.

### Step 2. Front Door's current ranges (every run)

```bash
set +H   # Cloud Shell Bash: without it, "!contains" below fails as a history expansion
export AFD_RANGES=$(az network list-service-tags -l southafricanorth \
  --query "values[?name=='AzureFrontDoor.Backend'].properties.addressPrefixes[] | [?!contains(@, ':')]" -o json | tr -d ' \n')
echo "$AFD_RANGES" | head -c 120; echo
```

It prints the start of a list like `["13.73.248.8/29",...`.

### Step 3. Stage 1: identities and vaults (first run only)

```bash
export POS_STAGE=foundation
az deployment group what-if -g rs-pos-prod -n pos-prod -p infra/prod.bicepparam
az deployment group create  -g rs-pos-prod -n pos-prod -p infra/prod.bicepparam
```

The preview lists what will be created (two identities, two vaults, diagnostic settings, role assignments); check it,
then run the second line. **Check:** in the portal, rs-pos-prod shows `kv-pos-prod-app`, `kv-pos-prod-ops`,
`id-pos-prod-app`, `id-pos-prod-jobs`. Role assignments can take a few minutes to apply before step 4 works.

### Step 4. The one-time secrets

These helpers write each value to a private file, store it, and delete the file. Paste them once per Cloud Shell
session:

```bash
umask 077
put() { az keyvault secret set --vault-name "$1" --name "$2" --file "$3" --output none && shred -u "$3" && echo "stored $2 in $1"; }
key()  { openssl rand -base64 48 | tr -d '\n' > s.txt; put "$1" "$2" s.txt; }
pass() { printf 'Pp7-%s' "$(LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 28)" > s.txt; put "$1" "$2" s.txt; }
name() { printf '%s' "$3" > s.txt; put "$1" "$2" s.txt; }
```

Then:

```bash
key  kv-pos-prod-app jwt-secret
key  kv-pos-prod-app offline-grant-signing-key
pass kv-pos-prod-app platform-db-password
name kv-pos-prod-ops sql-admin-login posadmin
pass kv-pos-prod-ops sql-admin-password
name kv-pos-prod-ops provisioner-db-login pos_provisioner
pass kv-pos-prod-ops provisioner-db-password
```

**The portal's client secret:** in the portal, Microsoft Entra ID, App registrations, POS Vendor Portal, Certificates &
secrets, New client secret (24 months). Copy its **Value** (not the Secret ID), then:

```bash
read -rs V && printf '%s' "$V" > s.txt && unset V && put kv-pos-prod-app portal-entra-client-secret s.txt
```

Paste the value and press Enter (nothing is shown). Note the expiry date: renew it before then with the same command.

**Check:** `az keyvault secret list --vault-name kv-pos-prod-app --query "[].name" -o tsv` lists four names, and the
same for `kv-pos-prod-ops` lists four. Never print a value.

### Step 5. Stage 2: everything else (and every later run)

```bash
export POS_STAGE=full
current() { az containerapp show -g rs-pos-prod -n "$1" --query "properties.template.containers[0].image" -o tsv 2>/dev/null; }
B=$(current ca-pos-prod-backend); F=$(current ca-pos-prod-frontend)
if [ -n "$B" ]; then export BACKEND_IMAGE=$B; else unset BACKEND_IMAGE; fi
if [ -n "$F" ]; then export FRONTEND_IMAGE=$F; else unset FRONTEND_IMAGE; fi
az deployment group what-if -g rs-pos-prod -n pos-prod -p infra/prod.bicepparam
az deployment group create  -g rs-pos-prod -n pos-prod -p infra/prod.bicepparam
```

(Run step 2 first in the same session.) The first time this takes 20 to 40 minutes (the SQL server and the Front Door
domain are the slow parts). The image lines keep whatever the apps run now, so an infrastructure run never puts an old
image back.

**Check:** the command ends with `"provisioningState": "Succeeded"`. Then:

```bash
az deployment group show -g rs-pos-prod -n pos-prod --query properties.outputs -o json
az containerapp revision list -g rs-pos-prod -n ca-pos-prod-backend --query "[].{name:name, running:properties.runningState}" -o table
az containerapp revision list -g rs-pos-prod -n ca-pos-prod-frontend --query "[].{name:name, running:properties.runningState}" -o table
```

The outputs show the Front Door ID, the endpoint and both apps' addresses; both revisions show `Running`.

### Step 6. The Front Door domain

Portal, rs-pos-shared, `afd-pos`, Domains: `*.pos.optimumscs.co.za` shows validation **Approved** and certificate
**Provisioned**. Allow up to an hour after step 5 (the TXT record `_dnsauth.pos` is created by the deployment).
A managed certificate for a wildcard is not renewed automatically: note its expiry date shown there (section 8).

### Step 7. Names resolve through Front Door

```bash
nslookup admin.pos.optimumscs.co.za
nslookup demo.pos.optimumscs.co.za
```

Both answer with a name ending in `azurefd.net` (the wildcard CNAME).

### Step 8. The portal's sign-in addresses (once)

Portal, Microsoft Entra ID, App registrations, POS Vendor Portal:

- Authentication, Web, Redirect URIs: add exactly these two (the first is the sign-in return, the second the sign-out
  return, sent as `post_logout_redirect_uri`, which Entra accepts only if it is listed here):
  - `https://admin.pos.optimumscs.co.za/api/portal/login/oauth2/code/entra`
  - `https://admin.pos.optimumscs.co.za/portal/sign-in`

  Remove any `admin.pos.optimumscs.com` address left from before the domain change.
- Token configuration: optional claim `auth_time` on the ID token (needed to archive a canteen).

### Step 9. The two SQL logins (once)

The platform login (`pos_platform`, owner of `pos_platform`) and the provisioner login (`pos_provisioner`, member of
`dbmanager` and `loginmanager` in `master`) are created once by you, with the two scripts in `infra/sql`, through the
break-glass way in (section 5):

```bash
# open (section 5)
MYIP=$(curl -s https://api.ipify.org)
az sql server update -g rs-pos-prod -n $SQL --enable-public-network true -o none
az sql server firewall-rule create -g rs-pos-prod -s $SQL -n owner-breakglass --start-ip-address $MYIP --end-ip-address $MYIP -o none

# the values, straight from the vaults into this session (never shown)
export PLATFORM_DB_PASSWORD=$(az keyvault secret show --vault-name kv-pos-prod-app -n platform-db-password --query value -o tsv)
export PROVISIONER_DB_LOGIN=$(az keyvault secret show --vault-name kv-pos-prod-ops -n provisioner-db-login --query value -o tsv)
export PROVISIONER_DB_PASSWORD=$(az keyvault secret show --vault-name kv-pos-prod-ops -n provisioner-db-password --query value -o tsv)

sqlcmd -S $SQL.database.windows.net -d master       --authentication-method ActiveDirectoryDefault -i infra/sql/bootstrap-master.sql
sqlcmd -S $SQL.database.windows.net -d pos_platform --authentication-method ActiveDirectoryDefault -i infra/sql/bootstrap-platform.sql
unset PLATFORM_DB_PASSWORD PROVISIONER_DB_LOGIN PROVISIONER_DB_PASSWORD

# close
az sql server firewall-rule delete -g rs-pos-prod -s $SQL -n owner-breakglass
az sql server update -g rs-pos-prod -n $SQL --enable-public-network false -o none
```

Both scripts finish without an error. (A second run reports "already exists" for the logins, which changes nothing.)

### Step 10. The first release

The backend's release pipeline is `.github/workflows/release-prod.yml` (T1-0e). A push to `release` starts it, and
so does GitHub, Actions, release-prod, Run workflow. It runs check-all, builds the image, then waits for your approval
(the `production` environment). A push deploys only when the `production` environment's variable `PROD_DEPLOY_MODE`
is `deploy`; when it is `build-only` or missing, the run pushes the image and stops. A run started by hand uses its
**mode** instead. First release: leave `PROD_DEPLOY_MODE` as build-only; after doc step 10, set it to deploy (GitHub,
Settings, Environments, production, Environment variables).

The **first** time the two jobs don't exist yet, so:

1. Actions, release-prod, Run workflow on `release`: mode **build-only**. Approve the release job. It pushes the image
   and stops; its summary shows the image name, `optimumscspos.azurecr.io/pos-backend:<commit>`. Copy it, and the
   frontend's image name from the frontend's pipeline.
2. In Cloud Shell (step 0's folder), run step 2, then step 5 with the two images instead of its two `current` lines:

   ```bash
   export POS_STAGE=full
   export BACKEND_IMAGE=optimumscspos.azurecr.io/pos-backend:<commit>
   export FRONTEND_IMAGE=optimumscspos.azurecr.io/pos-frontend:<tag>
   az deployment group what-if -g rs-pos-prod -n pos-prod -p infra/prod.bicepparam
   az deployment group create  -g rs-pos-prod -n pos-prod -p infra/prod.bicepparam
   ```

   The apps get their real ports and probes, and the two jobs are created.
3. Start the database update once and check it:

   ```bash
   E=$(az containerapp job start -g rs-pos-prod -n caj-pos-prod-migrate --query name -o tsv); echo "$E"
   az containerapp job execution show -g rs-pos-prod -n caj-pos-prod-migrate --job-execution-name "$E" --query properties.status -o tsv
   az containerapp job logs show -g rs-pos-prod -n caj-pos-prod-migrate --execution "$E" --container migrate
   ```

   Repeat the second line until it prints `Succeeded`; the third shows its output.

From then on each run, once approved, updates the database (`caj-pos-prod-migrate`, which must succeed), then the
backend (its new revision must be running and healthy), then `caj-pos-prod-provision`, and checks through Front Door
that `$SMOKE_BASE_URL/api/portal/me` answers 401. `SMOKE_BASE_URL` is an optional variable of the `production`
environment (default `https://admin.pos.optimumscs.co.za`). Until the domain is live (step 6), run it by hand with
**skip-smoke**.

**Check:** `https://admin.pos.optimumscs.co.za` shows the portal; Microsoft sign-in works;
`https://admin.pos.optimumscs.co.za/api/portal/me` answers 401 when not signed in. Once the demo canteen exists,
`https://demo.pos.optimumscs.co.za/api/health` answers `{"status":"UP",…}`. (`/api/health` at `admin.` is 404 by design:
the portal's address answers portal paths only.)

### Step 11. Smoke tests after the first release (AZ-1's open items)

**Only Front Door reaches the apps:**

```bash
curl -s -o /dev/null -w "%{http_code}\n" https://$(az containerapp show -g rs-pos-prod -n ca-pos-prod-backend --query properties.configuration.ingress.fqdn -o tsv)/health/live
```

From Cloud Shell (not Front Door) this prints `403`.

**Key Vault with the two identities:**

1. The backend's revision is Running (its Key Vault references resolved with id-pos-prod-app), and portal sign-in
   works (it read `portal-entra-client-secret`).
2. Create a canteen `smoketest` in the portal (step "Provisioning" below). Then
   `az keyvault secret list --vault-name kv-pos-prod-app --query "[?starts_with(name,'smoketest')].name" -o tsv` shows
   `smoketest-db-login` and `smoketest-db-password` (written by id-pos-prod-jobs), and the same for `kv-pos-prod-ops`
   shows `smoketest-db-migration-login` and `-password`.
3. The app's identity can't read the OPS vault:
   `az role assignment list --scope $(az keyvault show -n kv-pos-prod-ops --query id -o tsv) --query "[].principalName" -o tsv`
   lists only the jobs' identity and you.
4. In `law-pos` (Logs): `ContainerAppConsoleLogs_CL | where Log_s has "Key Vault" and Log_s has "HTTP"` returns
   nothing (no 403 or other Key Vault failure).

**X-Azure-ClientIP:** from Cloud Shell, sign in at the canteen with a wrong password, pretending to be another address:

```bash
curl -s -o /dev/null -w "%{http_code}\n" -H "X-Azure-ClientIP: 203.0.113.9" -H "Content-Type: application/json" \
  -d '{"email":"nobody@example.test","password":"wrong"}' https://smoketest.pos.optimumscs.co.za/api/auth/login
curl -s https://api.ipify.org; echo
```

Then, through the break-glass way in (section 5), connected to `pos_smoketest`:
`SELECT TOP 3 attempted_at, client_ip, remote_addr FROM login_attempts ORDER BY id DESC`. The newest row's `client_ip`
must be Cloud Shell's address (the second command's answer), **not** `203.0.113.9`. If it is `203.0.113.9`, Front Door
passes a client's own header through: report it (AZ-1's fallback is the left-most `X-Forwarded-For` entry).

**Provisioning on Azure SQL:**

1. In the portal, create the canteen `smoketest`; within about two minutes it shows **ACTIVE** (the provision job runs
   every minute).
2. `az sql db show -g rs-pos-prod -s $SQL -n pos_smoketest --query elasticPoolName -o tsv` prints `ep-pos-prod`.
3. Through the break-glass way in, connected to `master`: `SELECT name FROM sys.sql_logins WHERE name LIKE 'pos_smoketest%'`
   shows `pos_smoketest_app` and `pos_smoketest_migrate`; connected to `pos_platform`:
   `SELECT connection_options FROM tenant_databases WHERE database_name = 'pos_smoketest'` shows
   `encrypt=true;trustServerCertificate=false;hostNameInCertificate=*.database.windows.net`.
4. That it worked at all shows `dbmanager` and `loginmanager` are enough. If it failed, the portal shows the stage and
   its message; the job's log is in `law-pos` (`ContainerAppConsoleLogs_CL | where ContainerJobName_s == "caj-pos-prod-provision"`).
5. Archive `smoketest` in the portal afterwards.

## 5. The break-glass way into SQL

SQL has no public access. To connect yourself (a query, step 9, a smoke test):

```bash
MYIP=$(curl -s https://api.ipify.org)
az sql server update -g rs-pos-prod -n $SQL --enable-public-network true -o none
az sql server firewall-rule create -g rs-pos-prod -s $SQL -n owner-breakglass --start-ip-address $MYIP --end-ip-address $MYIP -o none
sqlcmd -S $SQL.database.windows.net -d <database> --authentication-method ActiveDirectoryDefault
```

Sign-in is with your Entra account (a member of pos-sql-admins). **Always close it afterwards:**

```bash
az sql server firewall-rule delete -g rs-pos-prod -s $SQL -n owner-breakglass
az sql server update -g rs-pos-prod -n $SQL --enable-public-network false -o none
```

From your own PC instead of Cloud Shell: use your PC's address in the firewall rule and SQL Server Management Studio
with "Microsoft Entra MFA". The emergency SQL admin (`sql-admin-login`, `sql-admin-password` in the OPS vault) is only
for when Entra sign-in itself fails. A deployment run (step 5) also sets public access off again.

## 6. Backups for new canteens

Backup retention is set per database in Azure SQL. The deployment sets it for `pos_platform`; a canteen database the
worker creates starts with Azure's default (7 days, no weekly backups). After creating canteens, run (any number of
times):

```bash
for db in $(az sql db list -g rs-pos-prod -s $SQL --query "[?name!='master'].name" -o tsv); do
  az sql db str-policy set -g rs-pos-prod -s $SQL -n "$db" --retention-days 14 --diffbackup-hours 24 -o none
  az sql db ltr-policy set -g rs-pos-prod -s $SQL -n "$db" --weekly-retention P12W -o none
  echo "backups set: $db"
done
```

## 7. Monthly cost (estimates)

USD list prices; South Africa North is usually 10 to 25 % higher. Check in the Azure pricing calculator.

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
| Key Vaults | ~1 |
| Log Analytics (first 5 GB a month free) | ~0–10 |
| Private DNS zone | ~1 |
| **Total** | **~220–310** |

**UAT later:** ~90–140 a month (section 9).

## 8. Changing production later

- **Pool size:** change `poolDtu` (and `perDatabaseMaxDtu`), run steps 2 and 5.
- **A secret's value:** run step 4's helper for that one name; the apps pick it up within 30 minutes (or restart the
  revision). Never delete a secret: purge protection keeps its name for 90 days.
- **Front Door's ranges:** steps 2 and 5, monthly.
- **The wildcard certificate:** before the expiry noted in step 6, Domains, `*.pos.optimumscs.co.za`, Revalidate, then
  rerun step 5 so the deployment writes the new `_dnsauth.pos` token; check step 6 again.
- **Rolling back the backend:** point the app and the two jobs at an earlier image:

  ```bash
  P=optimumscspos.azurecr.io/pos-backend:<earlier commit>
  az containerapp update     -g rs-pos-prod -n ca-pos-prod-backend    --container-name backend   --image $P
  az containerapp job update -g rs-pos-prod -n caj-pos-prod-migrate   --container-name migrate   --image $P
  az containerapp job update -g rs-pos-prod -n caj-pos-prod-provision --container-name provision --image $P
  ```

  or re-run that commit's release-prod run (Actions, the run, Re-run all jobs; its image is already in the registry
  and is used as it is). Database updates only go forward: nothing undoes a migration, and the earlier version runs on
  the newer schema. Roll back only to a version that works with it; otherwise fix forward.

## 9. Adding UAT later

1. Create `rs-pos-uat`, an Entra app registration for the UAT portal and a GitHub identity gh-pos-uat.
2. Copy `infra/prod.bicepparam` to `infra/uat.bicepparam` and change: `env = 'uat'`; `posDomain =
   'uat.pos.optimumscs.co.za'` (`baseDomain` and `portalHost` follow); `vnetAddressPrefix = '10.61.0.0/22'` and
   the two subnets; `sqlServerName = 'sql-optimumscs-pos-uat'`; `portalClientId`, `githubPrincipalId`; smaller sizes (`backendCpu '0.5'`, `backendMemory '1Gi'`,
   `frontendMinReplicas 0`), `provisionSchedule '*/5 * * * *'`, `backupRetentionDays 7`, `longTermWeeklyRetention ''`;
   optionally `poolEdition 'Basic'`.
3. Run steps 1 to 11 with `-g rs-pos-uat -n pos-uat -p infra/uat.bicepparam` and the `uat` names. UAT shares the Front
   Door profile (no second base fee), the registry and `law-pos`; it gets its own vaults, SQL server, pool and apps.

## 10. The release pipeline (AZ-3): done and remaining

Done (T1-0e, `.github/workflows/release-prod.yml`, step 10):
- The first release's one-off run (step 10); afterwards the pipeline swaps images and starts `caj-pos-prod-migrate`,
  waiting for it to succeed before the new backend revision.
- Image name `pos-backend`, tagged with the commit (never `latest`; a tag already in the registry is never pushed
  again).
- It signs in as gh-pos-prod with the `production` environment's federated credential; no secret.
- A push deploys only when the `production` environment's `PROD_DEPLOY_MODE` is `deploy` (missing: build-only).
- Pull requests to `feature/infrastructureUpdatesBE` and `release` run check-all (`.github/workflows/checks.yml`).

Remaining:
- On GitHub, check-all runs its backend steps (with a throwaway SQL Server). The frontend's steps and the local stack's
  (smoke, stack e2e) need POS_FE's repository and the Docker stack: they stay a local check before merging.
- The frontend's image (`pos-frontend`) and its release: the frontend repository's own pipeline.
- After each canteen is created, section 6 (backups); automating it would give the jobs' identity a SQL role on the
  server: a decision for later.
- Front Door's managed certificate on the wildcard domain isn't renewed automatically (section 8): check step 6's
  expiry date monthly; a Key Vault certificate is the fallback.
