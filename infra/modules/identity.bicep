// AZ-2 identities: one for the web apps (backend, frontend), one for the two jobs (migration, provisioning).

param env string
param location string

resource app 'Microsoft.ManagedIdentity/userAssignedIdentities@2023-01-31' = {
  name: 'id-pos-${env}-app'
  location: location
}

resource jobs 'Microsoft.ManagedIdentity/userAssignedIdentities@2023-01-31' = {
  name: 'id-pos-${env}-jobs'
  location: location
}

output appIdentityId string = app.id
output appPrincipalId string = app.properties.principalId
output appClientId string = app.properties.clientId
output jobsIdentityId string = jobs.id
output jobsPrincipalId string = jobs.properties.principalId
output jobsClientId string = jobs.properties.clientId
