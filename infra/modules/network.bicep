// AZ-2 network: the virtual network, a subnet for the Container Apps environment (workload profiles), a subnet for
// private endpoints, and the private DNS zone through which the apps reach Azure SQL's private endpoint.

@description('Environment name: prod, uat.')
param env string
param location string
@description('The virtual network, e.g. 10.60.0.0/22.')
param addressPrefix string
@description('The Container Apps environment subnet: at least a /27; a /23 leaves room to grow.')
param containerAppsSubnetPrefix string
@description('The private endpoints subnet.')
param privateEndpointsSubnetPrefix string

var vnetName = 'vnet-pos-${env}'

resource vnet 'Microsoft.Network/virtualNetworks@2024-05-01' = {
  name: vnetName
  location: location
  properties: {
    addressSpace: {
      addressPrefixes: [addressPrefix]
    }
    subnets: [
      {
        name: 'snet-aca'
        properties: {
          addressPrefix: containerAppsSubnetPrefix
          delegations: [
            {
              name: 'containerapps'
              properties: {
                serviceName: 'Microsoft.App/environments'
              }
            }
          ]
        }
      }
      {
        name: 'snet-pe'
        properties: {
          addressPrefix: privateEndpointsSubnetPrefix
          privateEndpointNetworkPolicies: 'Disabled'
        }
      }
    ]
  }
}

// privatelink.database.windows.net (the suffix from the cloud, not written out).
resource sqlZone 'Microsoft.Network/privateDnsZones@2024-06-01' = {
  name: 'privatelink${environment().suffixes.sqlServerHostname}'
  location: 'global'
}

resource sqlZoneLink 'Microsoft.Network/privateDnsZones/virtualNetworkLinks@2024-06-01' = {
  parent: sqlZone
  name: vnetName
  location: 'global'
  properties: {
    registrationEnabled: false
    virtualNetwork: {
      id: vnet.id
    }
  }
}

output containerAppsSubnetId string = resourceId('Microsoft.Network/virtualNetworks/subnets', vnet.name, 'snet-aca')
output privateEndpointsSubnetId string = resourceId('Microsoft.Network/virtualNetworks/subnets', vnet.name, 'snet-pe')
output sqlPrivateDnsZoneId string = sqlZone.id
