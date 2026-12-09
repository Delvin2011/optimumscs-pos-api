// AZ-2 role assignments on the existing container registry, in the shared resource group (a module has one scope,
// so these can't sit in access.bicep). The registry itself is never created or changed here.
//
// | Who              | Role    |
// |------------------|---------|
// | id-pos-<env>-app  | AcrPull |
// | id-pos-<env>-jobs | AcrPull |
// | gh-pos-<env>      | AcrPush |

param registryName string
param appPrincipalId string
param jobsPrincipalId string
param githubPrincipalId string

var acrPull = '7f951dda-4ed3-4680-a7ca-43fe172d538d'
var acrPush = '8311e382-0749-4cb8-b61a-304f252e45ec'

var grants = [
  {
    principalId: appPrincipalId
    role: acrPull
  }
  {
    principalId: jobsPrincipalId
    role: acrPull
  }
  {
    principalId: githubPrincipalId
    role: acrPush
  }
]

resource registry 'Microsoft.ContainerRegistry/registries@2023-07-01' existing = {
  name: registryName
}

resource registryRoles 'Microsoft.Authorization/roleAssignments@2022-04-01' = [
  for g in grants: {
    scope: registry
    name: guid(registry.id, g.principalId, g.role)
    properties: {
      principalId: g.principalId
      principalType: 'ServicePrincipal'
      roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', g.role)
    }
  }
]

output loginServer string = registry.properties.loginServer
