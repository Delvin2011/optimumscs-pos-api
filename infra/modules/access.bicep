// AZ-2 role assignments in the environment's resource group (the registry's are in registry-access.bicep: another
// resource group). Called twice by main.bicep: first the vault roles (stage foundation, so the owner can create the
// one-time secrets and the identities can read them before any app exists), then the release pipeline's roles on the
// apps and jobs (after they exist).
//
// | Who              | Role                            | Scope                     |
// |------------------|---------------------------------|---------------------------|
// | id-pos-<env>-app  | Key Vault Secrets User          | kv-pos-<env>-app          |
// | id-pos-<env>-jobs | Key Vault Secrets Officer       | kv-pos-<env>-ops          |
// | id-pos-<env>-jobs | Key Vault Secrets Officer       | kv-pos-<env>-app (writes new canteens' app logins) |
// | the owner        | Key Vault Secrets Officer       | both vaults               |
// | gh-pos-<env>      | Container Apps Contributor      | the backend and frontend apps |
// | gh-pos-<env>      | Container Apps Jobs Contributor | the two jobs              |

param appVaultName string = ''
param opsVaultName string = ''
param appPrincipalId string = ''
param jobsPrincipalId string = ''
param ownerObjectId string = ''
@description('The release pipeline identity (gh-pos-<env>) service principal object id.')
param githubPrincipalId string = ''
@description('Container apps the release pipeline updates (names); empty in the vault call.')
param appNames array = []
@description('Container Apps jobs the release pipeline updates and starts (names); empty in the vault call.')
param jobNames array = []

var roles = {
  keyVaultSecretsUser: '4633458b-17de-408a-b874-0445c86b69e6'
  keyVaultSecretsOfficer: 'b86a8fe4-44ce-4948-aee5-eccb2c155cd7'
  containerAppsContributor: '358470bc-b998-42bd-ab17-a7e34c199c0f'
  containerAppsJobsContributor: '4e3d2b60-56ae-4dc6-a233-09c8e5a82e68'
}

var vaultCall = !empty(appVaultName)

var vaultGrants = vaultCall
  ? [
      {
        vault: appVaultName
        principalId: appPrincipalId
        principalType: 'ServicePrincipal'
        role: roles.keyVaultSecretsUser
      }
      {
        vault: opsVaultName
        principalId: jobsPrincipalId
        principalType: 'ServicePrincipal'
        role: roles.keyVaultSecretsOfficer
      }
      {
        vault: appVaultName
        principalId: jobsPrincipalId
        principalType: 'ServicePrincipal'
        role: roles.keyVaultSecretsOfficer
      }
      {
        vault: appVaultName
        principalId: ownerObjectId
        principalType: 'User'
        role: roles.keyVaultSecretsOfficer
      }
      {
        vault: opsVaultName
        principalId: ownerObjectId
        principalType: 'User'
        role: roles.keyVaultSecretsOfficer
      }
    ]
  : []

resource vaults 'Microsoft.KeyVault/vaults@2023-07-01' existing = [
  for g in vaultGrants: {
    name: g.vault
  }
]

resource vaultRoles 'Microsoft.Authorization/roleAssignments@2022-04-01' = [
  for (g, i) in vaultGrants: {
    scope: vaults[i]
    name: guid(vaults[i].id, g.principalId, g.role)
    properties: {
      principalId: g.principalId
      principalType: g.principalType
      roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', g.role)
    }
  }
]

resource apps 'Microsoft.App/containerApps@2024-03-01' existing = [
  for name in appNames: {
    name: name
  }
]

resource appRoles 'Microsoft.Authorization/roleAssignments@2022-04-01' = [
  for (name, i) in appNames: {
    scope: apps[i]
    name: guid(apps[i].id, githubPrincipalId, roles.containerAppsContributor)
    properties: {
      principalId: githubPrincipalId
      principalType: 'ServicePrincipal'
      roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', roles.containerAppsContributor)
    }
  }
]

resource jobs 'Microsoft.App/jobs@2024-03-01' existing = [
  for name in jobNames: {
    name: name
  }
]

resource jobRoles 'Microsoft.Authorization/roleAssignments@2022-04-01' = [
  for (name, i) in jobNames: {
    scope: jobs[i]
    name: guid(jobs[i].id, githubPrincipalId, roles.containerAppsJobsContributor)
    properties: {
      principalId: githubPrincipalId
      principalType: 'ServicePrincipal'
      roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', roles.containerAppsJobsContributor)
    }
  }
]
