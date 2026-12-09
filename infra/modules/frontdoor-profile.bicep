// AZ-2 Front Door profile, in the shared resource group: created if absent, left as it is if present (shared by every
// environment). A module of its own because the backend needs its id (X-Azure-FDID, AZ-1) before the routes, which
// need the apps' addresses, can be made (frontdoor-routes.bicep).

param profileName string

resource profile 'Microsoft.Cdn/profiles@2024-02-01' = {
  name: profileName
  location: 'global'
  sku: {
    name: 'Standard_AzureFrontDoor'
  }
  properties: {
    // Long requests (reports, imports, the SSE streams between keep-alives) get up to 240 s.
    originResponseTimeoutSeconds: 240
  }
}

@description('The value Front Door sends in X-Azure-FDID: APP_FORWARDED_FRONTDOORID.')
output frontDoorId string = profile.properties.frontDoorId
