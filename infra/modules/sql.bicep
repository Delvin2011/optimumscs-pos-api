// AZ-2 Azure SQL: the logical server (public access off, reached through a private endpoint), its Entra admin group,
// SQL authentication kept on (the app, the worker and the migration job sign in with SQL logins: AZ-1), the elastic
// pool the worker creates canteen databases in, the platform database inside it, backups and auditing.
//
// Backup retention is a per-database setting in Azure SQL: set here for pos_platform; the canteen databases the worker
// creates later get theirs from the owner's step in docs/…-azure-infrastructure.md (section "Backups for new canteens").

param env string
@description('The SQL server name: globally unique in Azure (prod.bicepparam sqlServerName).')
param serverName string
param location string
param tenantId string
@secure()
@description('The emergency SQL admin login: read from the OPS vault (sql-admin-login) at deploy time.')
param adminLogin string
@secure()
@description('Its password: read from the OPS vault (sql-admin-password) at deploy time.')
param adminPassword string
@description('The Entra group that administers the server (pos-sql-admins).')
param sqlAdminsGroupName string
param sqlAdminsGroupObjectId string
param privateEndpointsSubnetId string
param sqlPrivateDnsZoneId string
@allowed(['Basic', 'Standard', 'Premium'])
param poolEdition string
@description('The pool size in eDTU.')
param poolDtu int
@description('The pool storage in GB.')
param poolMaxSizeGb int
@description('The most eDTU one database may use.')
param perDatabaseMaxDtu int
@minValue(1)
@maxValue(35)
param backupRetentionDays int
@description('Weekly long-term backups kept for this long (ISO 8601, e.g. P12W); empty: none.')
param longTermWeeklyRetention string
@description('law-pos: where the audit goes.')
param workspaceId string

var collation = 'SQL_Latin1_General_CP1_CI_AS'

resource server 'Microsoft.Sql/servers@2023-08-01' = {
  name: serverName
  location: location
  properties: {
    administratorLogin: adminLogin
    administratorLoginPassword: adminPassword
    version: '12.0'
    minimalTlsVersion: '1.2'
    publicNetworkAccess: 'Disabled'
    administrators: {
      administratorType: 'ActiveDirectory'
      principalType: 'Group'
      login: sqlAdminsGroupName
      sid: sqlAdminsGroupObjectId
      tenantId: tenantId
      // SQL authentication stays on: never Entra-only.
      azureADOnlyAuthentication: false
    }
  }
}

resource pool 'Microsoft.Sql/servers/elasticPools@2023-08-01' = {
  parent: server
  name: 'ep-pos-${env}'
  location: location
  sku: {
    name: '${poolEdition}Pool'
    tier: poolEdition
    capacity: poolDtu
  }
  properties: {
    maxSizeBytes: poolMaxSizeGb * 1024 * 1024 * 1024
    perDatabaseSettings: {
      minCapacity: 0
      maxCapacity: perDatabaseMaxDtu
    }
  }
}

resource platformDb 'Microsoft.Sql/servers/databases@2023-08-01' = {
  parent: server
  name: 'pos_platform'
  location: location
  sku: {
    name: 'ElasticPool'
    tier: poolEdition
    capacity: 0
  }
  properties: {
    elasticPoolId: pool.id
    collation: collation
  }
}

resource platformShortTerm 'Microsoft.Sql/servers/databases/backupShortTermRetentionPolicies@2023-08-01' = {
  parent: platformDb
  name: 'default'
  properties: {
    retentionDays: backupRetentionDays
  }
}

resource platformLongTerm 'Microsoft.Sql/servers/databases/backupLongTermRetentionPolicies@2023-08-01' = if (!empty(longTermWeeklyRetention)) {
  parent: platformDb
  name: 'default'
  properties: {
    weeklyRetention: longTermWeeklyRetention
  }
}

// Server auditing covers every database on the server, the canteens' included.
resource auditing 'Microsoft.Sql/servers/auditingSettings@2023-08-01' = {
  parent: server
  name: 'default'
  properties: {
    state: 'Enabled'
    isAzureMonitorTargetEnabled: true
  }
}

resource master 'Microsoft.Sql/servers/databases@2023-08-01' existing = {
  parent: server
  name: 'master'
}

resource auditToWorkspace 'Microsoft.Insights/diagnosticSettings@2021-05-01-preview' = {
  scope: master
  name: 'audit-to-law-pos'
  properties: {
    workspaceId: workspaceId
    logs: [
      {
        category: 'SQLSecurityAuditEvents'
        enabled: true
      }
    ]
  }
  dependsOn: [auditing]
}

resource privateEndpoint 'Microsoft.Network/privateEndpoints@2024-05-01' = {
  name: 'pe-sql-pos-${env}'
  location: location
  properties: {
    subnet: {
      id: privateEndpointsSubnetId
    }
    privateLinkServiceConnections: [
      {
        name: 'sql'
        properties: {
          privateLinkServiceId: server.id
          groupIds: ['sqlServer']
        }
      }
    ]
  }
}

resource privateEndpointDns 'Microsoft.Network/privateEndpoints/privateDnsZoneGroups@2024-05-01' = {
  parent: privateEndpoint
  name: 'default'
  properties: {
    privateDnsZoneConfigs: [
      {
        name: 'sql'
        properties: {
          privateDnsZoneId: sqlPrivateDnsZoneId
        }
      }
    ]
  }
}

output serverFqdn string = server.properties.fullyQualifiedDomainName
output serverName string = server.name
output poolName string = pool.name
