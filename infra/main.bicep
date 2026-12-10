// AZ-2: the canteen POS in Azure, one environment per run (docs/2026-12-09-azure-infrastructure.md).
// Deployed to the environment's resource group (rs-pos-prod); the Front Door profile, its routing and the registry
// roles go to the shared resource group, where the DNS zone, the registry and law-pos already are.
//
// Two stages on the first run:
//   foundation  the identities, the two vaults and their roles: the owner then creates the one-time secrets;
//   full        everything (default): needs those secrets (Key Vault references, the SQL admin login).

targetScope = 'resourceGroup'

@allowed(['foundation', 'full'])
param stage string = 'full'

@description('Environment name: prod, uat. Every name follows it.')
param env string
param location string = resourceGroup().location
@description('The shared resource group: the DNS zone, the registry, law-pos, and the Front Door profile.')
param sharedResourceGroup string

param tenantId string
param ownerObjectId string
param githubPrincipalId string
param sqlAdminsGroupName string
param sqlAdminsGroupObjectId string
param portalClientId string

param registryName string
param workspaceName string
param zoneName string
param frontDoorProfileName string

param baseDomain string
param portalHost string

param vnetAddressPrefix string
param containerAppsSubnetPrefix string
param privateEndpointsSubnetPrefix string

@description('The SQL server name: globally unique in Azure, so set per environment rather than derived from env.')
param sqlServerName string
param poolEdition string
param poolDtu int
param poolMaxSizeGb int
param perDatabaseMaxDtu int
param backupRetentionDays int
param longTermWeeklyRetention string

param placeholderImage string = 'mcr.microsoft.com/k8se/quickstart:latest'
param backendImage string
param frontendImage string
param backendCpu string
param backendMemory string
param frontendCpu string
param frontendMemory string
param frontendMinReplicas int
param frontendMaxReplicas int
param provisionSchedule string
param frontDoorRanges array

param loginProtectionMode string
param deviceTrustMode string

var full = stage == 'full'

resource workspace 'Microsoft.OperationalInsights/workspaces@2023-09-01' existing = {
  name: workspaceName
  scope: resourceGroup(sharedResourceGroup)
}

module identity 'modules/identity.bicep' = {
  name: 'pos-${env}-identity'
  params: {
    env: env
    location: location
  }
}

module keyvault 'modules/keyvault.bicep' = {
  name: 'pos-${env}-keyvault'
  params: {
    env: env
    location: location
    tenantId: tenantId
    workspaceId: workspace.id
  }
}

module vaultAccess 'modules/access.bicep' = {
  name: 'pos-${env}-access-vaults'
  params: {
    appVaultName: keyvault.outputs.appVaultName
    opsVaultName: keyvault.outputs.opsVaultName
    appPrincipalId: identity.outputs.appPrincipalId
    jobsPrincipalId: identity.outputs.jobsPrincipalId
    ownerObjectId: ownerObjectId
  }
}

// --- stage full -------------------------------------------------------------------------------------------------

resource opsVault 'Microsoft.KeyVault/vaults@2023-07-01' existing = {
  name: 'kv-pos-${env}-ops'
}

module network 'modules/network.bicep' = if (full) {
  name: 'pos-${env}-network'
  params: {
    env: env
    location: location
    addressPrefix: vnetAddressPrefix
    containerAppsSubnetPrefix: containerAppsSubnetPrefix
    privateEndpointsSubnetPrefix: privateEndpointsSubnetPrefix
  }
}

module sql 'modules/sql.bicep' = if (full) {
  name: 'pos-${env}-sql'
  params: {
    env: env
    serverName: sqlServerName
    location: location
    tenantId: tenantId
    // Read from the OPS vault at deploy time: never in a file or an output.
    adminLogin: opsVault.getSecret('sql-admin-login')
    adminPassword: opsVault.getSecret('sql-admin-password')
    sqlAdminsGroupName: sqlAdminsGroupName
    sqlAdminsGroupObjectId: sqlAdminsGroupObjectId
    privateEndpointsSubnetId: network!.outputs.privateEndpointsSubnetId
    sqlPrivateDnsZoneId: network!.outputs.sqlPrivateDnsZoneId
    poolEdition: poolEdition
    poolDtu: poolDtu
    poolMaxSizeGb: poolMaxSizeGb
    perDatabaseMaxDtu: perDatabaseMaxDtu
    backupRetentionDays: backupRetentionDays
    longTermWeeklyRetention: longTermWeeklyRetention
    workspaceId: workspace.id
  }
  dependsOn: [keyvault]
}

module registryAccess 'modules/registry-access.bicep' = if (full) {
  name: 'pos-${env}-access-registry'
  scope: resourceGroup(sharedResourceGroup)
  params: {
    registryName: registryName
    appPrincipalId: identity.outputs.appPrincipalId
    jobsPrincipalId: identity.outputs.jobsPrincipalId
    githubPrincipalId: githubPrincipalId
  }
}

module frontDoorProfile 'modules/frontdoor-profile.bicep' = if (full) {
  name: 'pos-${env}-frontdoor-profile'
  scope: resourceGroup(sharedResourceGroup)
  params: {
    profileName: frontDoorProfileName
  }
}

module apps 'modules/containerapps.bicep' = if (full) {
  name: 'pos-${env}-containerapps'
  params: {
    env: env
    location: location
    containerAppsSubnetId: network!.outputs.containerAppsSubnetId
    workspaceName: workspaceName
    sharedResourceGroup: sharedResourceGroup
    registryLoginServer: registryAccess!.outputs.loginServer
    appIdentityId: identity.outputs.appIdentityId
    appClientId: identity.outputs.appClientId
    jobsIdentityId: identity.outputs.jobsIdentityId
    jobsClientId: identity.outputs.jobsClientId
    backendImage: backendImage
    frontendImage: frontendImage
    placeholderImage: placeholderImage
    frontDoorId: frontDoorProfile!.outputs.frontDoorId
    frontDoorRanges: frontDoorRanges
    sqlServerFqdn: sql!.outputs.serverFqdn
    elasticPoolName: sql!.outputs.poolName
    appVaultName: keyvault.outputs.appVaultName
    opsVaultName: keyvault.outputs.opsVaultName
    baseDomain: baseDomain
    portalHost: portalHost
    tenantId: tenantId
    portalClientId: portalClientId
    loginProtectionMode: loginProtectionMode
    deviceTrustMode: deviceTrustMode
    backendCpu: backendCpu
    backendMemory: backendMemory
    frontendCpu: frontendCpu
    frontendMemory: frontendMemory
    frontendMinReplicas: frontendMinReplicas
    frontendMaxReplicas: frontendMaxReplicas
    provisionSchedule: provisionSchedule
  }
  // The identities must be able to read the vaults before Container Apps resolves the Key Vault references.
  dependsOn: [vaultAccess]
}

module appAccess 'modules/access.bicep' = if (full) {
  name: 'pos-${env}-access-apps'
  params: {
    githubPrincipalId: githubPrincipalId
    appNames: apps!.outputs.appNames
    jobNames: apps!.outputs.jobNames
  }
}

module frontDoorRoutes 'modules/frontdoor-routes.bicep' = if (full) {
  name: 'pos-${env}-frontdoor-routes'
  scope: resourceGroup(sharedResourceGroup)
  params: {
    env: env
    profileName: frontDoorProfileName
    zoneName: zoneName
    baseDomain: baseDomain
    backendAddress: apps!.outputs.backendAddress
    frontendAddress: apps!.outputs.frontendAddress
  }
}

output stage string = stage
output appVaultName string = keyvault.outputs.appVaultName
output opsVaultName string = keyvault.outputs.opsVaultName
output frontDoorId string = full ? frontDoorProfile!.outputs.frontDoorId : ''
output frontDoorEndpoint string = full ? frontDoorRoutes!.outputs.endpointHostName : ''
output backendAddress string = full ? apps!.outputs.backendAddress : ''
output frontendAddress string = full ? apps!.outputs.frontendAddress : ''
output sqlServer string = full ? sql!.outputs.serverFqdn : ''
