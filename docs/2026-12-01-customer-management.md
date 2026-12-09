# Customer management in the vendor portal (T3-2)

OptimumSCS operators, signed in to the vendor portal with Entra ID (`docs/2026-11-30-operator-sign-in.md`), create,
suspend, reactivate and archive customers, update a customer's database, and send a new customer's first admin their
link. The web app only reads and changes the platform database and queues work; a separate process, the
**provisioning worker**, creates databases and logins. The portal's screens are T3-3.

```
operator ──► portal API (web app) ──► platform database: tenants, tenant_hosts, provisioning_requests (queue)
                                                                   │
                       provisioning worker (own process, own login) ◄┘
                         │ database, logins ──► SQL Server (provisioner login)
                         │ passwords        ──► secret store: app folder (the app reads) / worker folder (worker only)
                         │ schema, first admin ──► the new customer database (its migration login)
                         └ ACTIVE ──► platform database ──► the app serves <slug>.pos.… within the directory refresh (30 s)
```

## 1. The API

At the portal's address only, for operators only, CSRF on every POST (T3-1's security chain). Every write is a row in
the operators' audit log (`operator_audit`): action, target (the slug), result, a fixed reason code when refused, and
the operator's own words for a suspend or an archive (`detail`). Refusals answer `{"error": "...", "code": "..."}`.

| Endpoint | Does | Refused with |
|---|---|---|
| `GET /portal/customers` | Every customer: slug, name, status, address, schema version and the app's, last run, open request, checklist `done/total` | |
| `GET /portal/customers/{slug}` | The same, the checklist (section 4), the last 20 requests and 50 runs. No secret anywhere | 404 `CUSTOMER_NOT_FOUND` |
| `POST /portal/customers` `{slug, name, firstAdminEmail, firstAdminName}` | Creates the customer PROVISIONING at `<slug>.<app.customers.base-domain>`, a `CREATE` run and a PROVISION request; **202** `{slug, status, requestId}` | 400 `INVALID_SLUG` (3-40 lower-case letters, digits and single hyphens, a letter or digit at each end), `RESERVED_SLUG`, `INVALID_NAME`, `INVALID_FIRST_ADMIN_EMAIL`, `INVALID_FIRST_ADMIN_NAME`; 409 `SLUG_TAKEN`, `ADDRESS_TAKEN` |
| `POST …/{slug}/suspend` `{reason}` | ACTIVE or MIGRATION_FAILED → SUSPENDED | 400 `INVALID_REASON`; 409 `WRONG_STATUS`, `REQUEST_OPEN` |
| `POST …/{slug}/reactivate` | SUSPENDED → ACTIVE | 409 `WRONG_STATUS`, `REQUEST_OPEN` |
| `POST …/{slug}/archive` `{reason}` | Any status but ARCHIVED → ARCHIVED; the customer's pool is closed; the data is kept (deleting it is not part of T3). Final in T3 | 401 `RECENT_SIGN_IN_REQUIRED` (`details.signInUrl`: sign in again, T3-1 section 5); 400 `INVALID_REASON`; 409 `WRONG_STATUS`, `REQUEST_OPEN` |
| `POST …/{slug}/update-database` | Queues a MIGRATE request (T1-4's update, run by the worker); **202** | 409 `WRONG_STATUS` (ACTIVE, MIGRATION_FAILED or SUSPENDED only), `NO_DATABASE`, `REQUEST_OPEN` |
| `POST …/{slug}/retry` | Queues PROVISION again after a failure, with the same first admin; **202** | 409 `WRONG_STATUS`, `NOTHING_TO_RETRY` |
| `POST …/{slug}/first-admin-invite` | A new link for the first admin, the earlier one revoked: `{link, expiresAt}` (72 hours), **returned once**, `Cache-Control: no-store` | 409 `WRONG_STATUS` (ACTIVE only), `NO_FIRST_ADMIN`, `FIRST_ADMIN_SET_UP` (an admin has signed in: more admins come from the staff screen) |

**Status changes** go through the same code as `TenantRegisterCommand` (`PlatformCustomers`): one transaction under
the `pos-platform-register` lock, and a `provisioning_runs` row naming the operator. The instance that made the change
refreshes its customer directory at once; every other instance within `app.tenancy.directory-cache-ttl` (30 s).

**Reserved names:** the list is `CustomerNames.RESERVED`, the one source. The platform database refuses the same names
(`CK_tenants_slug_not_reserved`, platform V5 and V6; `PlatformMigrationIntegrationTests` tries each), and the stack's
scripts keep them in their own list (`_common.ps1`; `devstack.tests.ps1` checks it has every one). A slug with `--` is
refused too: `<slug>-db-password` must be a valid secret name.

**The first admin's link** is made through the customer's own pool (its app login) with T0-6a's code (`FirstAdmins`):
only the token's hash is stored in the customer's database; the link is in the response only, never in a log line, an
audit row, a run row or the platform database.

## 2. The provisioning worker

`ProvisioningWorkerCommand`: the app's image with another command. It applies the platform migrations, then takes
requests one at a time from `provisioning_requests` (platform V6), polling every 5 s, or with `--once` handles what is
queued and exits (exit code 4 if one failed). One line per request.

**PROVISION**, in order; each stage is a `provisioning_runs` row (`PROVISION_<STAGE>`, linked by `request_id`):

| Stage | Does | Running it again |
|---|---|---|
| `DATABASE` | `pos_<slug>` (hyphens as `_`; never a system database's name) with collation `SQL_Latin1_General_CP1_CI_AS` | Made only if missing; the collation is checked |
| `LOGINS` | `pos_<slug>_app` (db_datareader, db_datawriter, GRANT EXECUTE) and `pos_<slug>_migrate` (db_owner), each with a generated 32-character password, **stored first**: the app login's in the app folder, the migration login's in the worker folder | A stored password is reused and the login set to it. A login that exists **without** a stored password wasn't made by the worker: it is left alone and the stage fails |
| `REGISTER` | `tenant_databases`: server, database, the four secret names (`<slug>-db-login`, `-db-password`, `-db-migration-login`, `-db-migration-password`), built from the baseline | The same values: UNCHANGED |
| `SCHEMA` | The B116 baseline, the migrations after it and the starter template (T0-7), as the migration login | A database it started from the baseline is continued: only what is pending; the starter adds only missing rows |
| `MIGRATE` | T1-4's update (`CustomerMigrator`): records the version | UNCHANGED |
| `FIRST_ADMIN` | The first admin, with no credentials and **no link**: the operator sends it from the portal | An admin who has signed in: UNCHANGED |
| `ACTIVATE` | PROVISIONING → ACTIVE | Any other status is left as it is |

**A failure** ends the request FAILED with `STAGE: message` (never a secret: every password the request used, and the
provisioner's, is blanked); its stage row is FAILED; the customer stays PROVISIONING. The operator fixes the cause and
presses **retry**: every stage runs again, the ones already done changing nothing.

**MIGRATE** requests run `CustomerMigrator` for that customer, as `MigrateCustomersCommand --customer` does: success puts a
MIGRATION_FAILED customer back to ACTIVE; a failure makes an ACTIVE one MIGRATION_FAILED.

**Two workers, or a worker that stops.** A worker claims a request in one statement (`UPDATE TOP (1) … WITH (UPDLOCK,
READPAST)`): the oldest QUEUED one, or a RUNNING one whose lease (5 minutes, renewed before each stage) has run out. Its
id goes on the row; a worker that lost the request can't renew or finish it and stops without recording anything. So two
workers never run the same request, and a stopped worker's request is taken over once its lease runs out: the stage it
left RUNNING is closed as FAILED and the new worker runs every stage again. At most one open request per customer
(`UX_provisioning_requests_one_open`).

**Settings** (environment only, never printed): `APP_TENANCY_PLATFORM_URL`, `_USERNAME`, `_PASSWORD`;
`PROVISIONING_SQL_SERVER`, `_PORT` (1433), `_OPTIONS` (where new databases go, as the app reaches them);
`PROVISIONING_SQL_USERNAME`, `_PASSWORD` (the provisioner login); `PROVISIONING_SECRETS_APP`, `_WORKER` (the two
folders); `PROVISIONING_COLLATION`, `PROVISIONING_POLL_SECONDS` (5), `PROVISIONING_LEASE_SECONDS` (300). Secrets are read
from `SECRET_<NAME>` first, then the two folders.

## 3. The secret store

`SecretStore` (`put`, `exists`) is the writable side of T1-1's `SecretResolver`, used only by the worker. Locally,
`FileSecretStore`: one file per secret name, holding only the value, written to a temporary file and moved over the old
one (owner-only where the file system has POSIX permissions). Two folders, both git-ignored:

| Folder | Holds | Read by |
|---|---|---|
| `devstack/.secrets/app` | The customers' app logins | The backend (read-only mount, `APP_SECRETS_DIRECTORIES=/secrets/app`), the worker, the migration command |
| `devstack/.secrets/worker` | The customers' migration logins | The worker and the migration command only |

The app's resolver reads `SECRET_<NAME>` from the environment first, then the folders of `app.secrets.directories`, under
the same names. Nothing logs, prints or returns a value. In Azure a Key Vault store goes behind the same interface (T1-0b,
section 7).

## 4. The onboarding checklist

Read-only, per customer:

| Item | From |
|---|---|
| `DATABASE_READY` | The platform database: a database registered and a schema version recorded |
| `SCHEMA_CURRENT` | The recorded version is the app's |
| `FIRST_ADMIN_INVITED`, `INVITE_ACCEPTED` | Count of FIRST_ADMIN invites, and of used ones |
| `MENU_ITEMS` | Count of active menu items |
| `TILL_REGISTERED` | Count of active devices |
| `FIRST_SALE` | Whether any order not voided or refunded exists |

The last five are **counts only**, read through the customer's pool inside its customer context (ACTIVE customers only,
3 s timeout); no name, email, amount or other customer data reaches the portal. They are kept for **60 seconds** per
customer (the list reads every customer) and dropped when the portal changes that customer. `countsRead: false` when they
couldn't be read.

## 5. Onboarding a customer: the operator's steps

1. Agree the customer's address name (the slug), its name, and its first admin's name and email.
2. Portal: create the customer. The worker provisions it (seconds); the customer shows ACTIVE, checklist 2 of 7.
   If it shows a failed request, read its message, fix the cause, and press retry.
3. Portal: get the first admin's link, once, and send it over a private channel (as in
   `docs/2026-11-21-first-admin-and-invites.md`, section 3). Lost or expired: get a new one; the old one stops working.
4. The first admin accepts it and does the onboarding settings (go-live checklist item 15); the checklist follows:
   invite accepted, menu items, a till, the first sale.
5. A database update failed (MIGRATION_FAILED): fix the cause, then **update database**.

## 6. On the local stack

With `PORTAL_ENABLED=true` (T3-1), `up.ps1` also makes the provisioner login `pos_provisioner` (dbcreator and
securityadmin; its password `PROVISIONER_DB_PASSWORD` in `devstack/stack.env`, a password of its own) and starts the
`provisioner` container beside the backend. Customers made in the portal are at `https://<slug>.pos.localhost`;
`status.ps1` shows the queue and the worker. demo and testcustomer are still made by `up.ps1` as before. A full
`reset.ps1` removes every customer made in the portal (its database, its two logins, its secret files in both folders
and its platform rows), listing them before you type `RESET`, so the same slug can be created again afterwards.

**Proving a full onboarding** (manual: it needs your Entra sign-in):

```powershell
.\devstack\scripts\onboarding-check.ps1
```

It asks for your portal session (the `POS_PORTAL` cookie of https://admin.pos.localhost, from the browser's developer
tools, typed hidden), then creates `chk<random>` through the API, waits for ACTIVE, accepts the first admin's link and
signs in at the customer's address, suspends (503), reactivates (200) and archives it (404; it asks for a fresh session if
yours is older than 10 minutes), and removes its database, logins, secrets and platform rows. Nothing secret is shown.

## 7. In Azure (T1-0b, T1-0e)

| Part | T1-0b / T1-0e sets up |
|---|---|
| **The worker** | A Container Apps **job** with the app's image and `ProvisioningWorkerCommand --once`, on a schedule (every minute), or one always-on replica without `--once`. Its own managed identity |
| **Its database rights** | On the customers' logical server: AZ-1: `dbmanager` and `loginmanager` in `master` for the provisioner, a SQL login (`provisioner-db-login`, its password in the OPS vault). The web app has neither |
| **New databases** | `PROVISIONING_SQL_SERVER` the logical server. AZ-1: in the elastic pool `PROVISIONING_ELASTIC_POOL`; logins with a password only; the stored connection options always encrypted (`docs/2026-12-09-azure-readiness.md`, section 5) |
| **Secrets** | AZ-1: Key Vault (`APP_SECRETS_SOURCE=key-vault`) with the same names, in two vaults: `kv-pos-prod-app` (`*-db-login`, `*-db-password`, readable by the app) and `kv-pos-prod-ops` (`*-db-migration-*`, the provisioner's; the jobs only). The worker's identity writes both |
| **Addresses** | `app.customers.base-domain=pos.optimumscs.com`; Front Door's wildcard `*.pos.optimumscs.com` |
| **The portal session** | Held in memory (T3-1): one web replica, or a shared session store before scaling out |

## 8. Tests

| Test | Proves |
|---|---|
| `PortalCustomersIntegrationTests` (5) | Operators only, the portal's address only, CSRF on every write; creating: the slug's rule, `--`, every reserved name, taken names, the queue, retry; suspend (503 at once), reactivate, archive (a recent sign-in; 404; the pool closed); database updates once per customer; the first admin's link once, `no-store`, its hash only stored, never in the output, audit or runs; the checklist's counts and no customer data; everything audited |
| `ProvisioningWorkerIntegrationTests` (6) | Every stage to ACTIVE and the app login serving the customer; a failure at each stage, then a retry; a stopped worker taken over after its lease; two workers on one request; a MIGRATE request; a login the worker didn't make left alone; no password in the output, a run or a request |
| `ProvisioningWorkerCommandTest` (2) | Missing settings named, credentials refused, no value printed |
| `FileSecretStoreTest` (5) | The store and its reader; the web app's reader can't read a worker secret; whole replacement; bad names |
| `PlatformMigrationIntegrationTests` | V6: the queue's rules, the run's link, every reserved name refused |
| `devstack.tests.ps1` | The backend gets the app folder read-only and nothing of the worker's; the provisioner login; the folders git-ignored |
| The commands' own tests | Unchanged by moving their work into the shared services (`ops` → `provisioning`) |
