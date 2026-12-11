// AZ-2 production values (docs/2026-12-09-azure-infrastructure.md). No secrets: every value here is a name, an id or
// a size. Three values come from the shell when the owner runs the deployment (the doc's commands set them):
//   POS_STAGE        foundation on the very first run, then full (the default);
//   AFD_RANGES       Front Door's backend IPv4 ranges as a JSON array, fetched fresh on every run;
//   BACKEND_IMAGE,   the images the apps run now, so a re-run never puts an old one back;
//   FRONTEND_IMAGE   the placeholder until the first release.
using 'main.bicep'

param stage = readEnvironmentVariable('POS_STAGE', 'full')
param env = 'prod'
param location = 'southafricanorth'
param sharedResourceGroup = 'rs-pos-shared'

param tenantId = '0336bb3c-107f-40d2-a6ef-3f0fe401658f'
param ownerObjectId = '23d43ce2-7b15-429e-ae9c-dc342744b54b'
// gh-pos-prod (federated credentials for the GitHub `production` environment).
param githubPrincipalId = 'fa38b23f-50d8-4f42-8ce1-5942300a442a'
param sqlAdminsGroupName = 'pos-sql-admins'
param sqlAdminsGroupObjectId = '6933bf78-a2f8-4393-9cc4-b9614021d9e4'
// The "POS Vendor Portal" app registration (client id). Its secret is in kv-pos-prod-app, never here.
param portalClientId = '1531bc98-c612-4c5e-bda2-6a2b6067d3f4'

param registryName = 'optimumscspos'
param workspaceName = 'law-pos'
param zoneName = 'optimumscs.co.za'
param frontDoorProfileName = 'afd-pos'

// The POS's base domain, written once: customers at <slug>.<base domain>, the portal at admin.<base domain>; Front
// Door's *.<base domain> and its records (*.pos, _dnsauth.pos) go in the zone above.
var posDomain = 'pos.optimumscs.co.za'
param baseDomain = posDomain
param portalHost = 'admin.${posDomain}'

param vnetAddressPrefix = '10.60.0.0/22'
param containerAppsSubnetPrefix = '10.60.0.0/23'
param privateEndpointsSubnetPrefix = '10.60.2.0/27'

// Globally unique in Azure. The private endpoint and the apps' and jobs' JDBC URLs get it through the deployment; the
// doc's commands read it from here (step 0).
param sqlServerName = 'sql-optimumscs-pos-prod'

// 10 to 20 small canteens: Standard 50 eDTU shared, one database up to all 50.
param poolEdition = 'Standard'
param poolDtu = 50
param poolMaxSizeGb = 50
param perDatabaseMaxDtu = 50
param backupRetentionDays = 14
param longTermWeeklyRetention = 'P12W'

param backendImage = readEnvironmentVariable('BACKEND_IMAGE', 'mcr.microsoft.com/k8se/quickstart:latest')
param frontendImage = readEnvironmentVariable('FRONTEND_IMAGE', 'mcr.microsoft.com/k8se/quickstart:latest')
param backendCpu = '1.0'
param backendMemory = '2Gi'
param frontendCpu = '0.5'
param frontendMemory = '1Gi'
param frontendMinReplicas = 1
param frontendMaxReplicas = 2
param provisionSchedule = '* * * * *'
param frontDoorRanges = json(readEnvironmentVariable('AFD_RANGES', '[]'))

// Production: sign-in attempts are blocked when a rule triggers; tills must be registered (an admin registers each
// till's browser after a password sign-in; until then that till's PIN sign-in is refused).
param loginProtectionMode = 'enforce'
param deviceTrustMode = 'required'
