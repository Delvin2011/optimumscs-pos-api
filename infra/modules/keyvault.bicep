// AZ-2 Key Vault: the APP vault (what the web app may read) and the OPS vault (the jobs only), as AZ-1 decided
// (docs/2026-12-09-azure-readiness.md, section 1). Role-based access only, soft delete and purge protection, public
// endpoint (every read needs an Entra identity with a role), audit logs to law-pos. The OPS vault allows template
// deployments, so the deployment can read the SQL admin login and password from it.

param env string
param location string
param tenantId string
@description('law-pos: the Log Analytics workspace the audit logs go to.')
param workspaceId string

var vaults = [
  {
    name: 'kv-pos-${env}-app'
    templateDeployment: false
  }
  {
    name: 'kv-pos-${env}-ops'
    templateDeployment: true
  }
]

resource vault 'Microsoft.KeyVault/vaults@2023-07-01' = [
  for v in vaults: {
    name: v.name
    location: location
    properties: {
      tenantId: tenantId
      sku: {
        family: 'A'
        name: 'standard'
      }
      enableRbacAuthorization: true
      enableSoftDelete: true
      softDeleteRetentionInDays: 90
      enablePurgeProtection: true
      enabledForTemplateDeployment: v.templateDeployment
      publicNetworkAccess: 'Enabled'
      networkAcls: {
        defaultAction: 'Allow'
        bypass: 'AzureServices'
      }
    }
  }
]

resource diagnostics 'Microsoft.Insights/diagnosticSettings@2021-05-01-preview' = [
  for (v, i) in vaults: {
    scope: vault[i]
    name: 'audit-to-law-pos'
    properties: {
      workspaceId: workspaceId
      logs: [
        {
          categoryGroup: 'audit'
          enabled: true
        }
      ]
    }
  }
]

output appVaultName string = vault[0].name
output opsVaultName string = vault[1].name
