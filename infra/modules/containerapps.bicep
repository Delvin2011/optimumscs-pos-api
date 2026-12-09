// AZ-2 Container Apps: the environment (workload profiles, Consumption profile, in the vnet, logs to law-pos), the
// backend and frontend apps, and the two jobs (database update, provisioning). Settings follow AZ-1's doc
// (docs/2026-12-09-azure-readiness.md); secrets are Key Vault references only.
//
// Both apps' ingress admits only Front Door's published ranges (AzureFrontDoor.Backend, passed in on every run); the
// backend also refuses any request without our Front Door's id (X-Azure-FDID, AZ-1).
//
// While an image is the public placeholder, the app answers on port 80 with the platform's default probes, so its
// revision runs; with a real image, the real port and AZ-1's /health/live probes. The jobs exist once the backend
// image is real (the placeholder can't run them).

param env string
param location string
param containerAppsSubnetId string
param workspaceName string
param sharedResourceGroup string
param registryLoginServer string

param appIdentityId string
param appClientId string
param jobsIdentityId string
param jobsClientId string

param backendImage string
param frontendImage string
@description('The public placeholder image used before the first release.')
param placeholderImage string

@description('Our Front Door profile\'s id (X-Azure-FDID).')
param frontDoorId string
@minLength(1)
@description('Front Door\'s backend IPv4 ranges (service tag AzureFrontDoor.Backend), fetched on every run.')
param frontDoorRanges array

param sqlServerFqdn string
param elasticPoolName string
param appVaultName string
param opsVaultName string

param baseDomain string
param portalHost string
param tenantId string
param portalClientId string
@allowed(['off', 'monitor', 'enforce'])
param loginProtectionMode string
@allowed(['off', 'optional', 'required'])
param deviceTrustMode string

param backendCpu string
param backendMemory string
param frontendCpu string
param frontendMemory string
param frontendMinReplicas int
param frontendMaxReplicas int
@description('The provisioning job\'s schedule (cron, UTC).')
param provisionSchedule string

var backendName = 'ca-pos-${env}-backend'
var frontendName = 'ca-pos-${env}-frontend'
var migrateJobName = 'caj-pos-${env}-migrate'
var provisionJobName = 'caj-pos-${env}-provision'

var backendIsPlaceholder = backendImage == placeholderImage
var frontendIsPlaceholder = frontendImage == placeholderImage

var vaultDns = environment().suffixes.keyvaultDns
var appVault = 'https://${appVaultName}${vaultDns}/secrets/'
var opsVault = 'https://${opsVaultName}${vaultDns}/secrets/'
var azureSqlOptions = 'encrypt=true;trustServerCertificate=false;hostNameInCertificate=*${environment().suffixes.sqlServerHostname}'
var platformUrl = 'jdbc:sqlserver://${sqlServerFqdn}:1433;databaseName=pos_platform;${azureSqlOptions}'

resource workspace 'Microsoft.OperationalInsights/workspaces@2023-09-01' existing = {
  name: workspaceName
  scope: resourceGroup(sharedResourceGroup)
}

resource environment_ 'Microsoft.App/managedEnvironments@2024-03-01' = {
  name: 'cae-pos-${env}'
  location: location
  properties: {
    appLogsConfiguration: {
      destination: 'log-analytics'
      logAnalyticsConfiguration: {
        customerId: workspace.properties.customerId
        sharedKey: workspace.listKeys().primarySharedKey
      }
    }
    vnetConfiguration: {
      infrastructureSubnetId: containerAppsSubnetId
      internal: false
    }
    workloadProfiles: [
      {
        name: 'Consumption'
        workloadProfileType: 'Consumption'
      }
    ]
    zoneRedundant: false
  }
}

var backendAddress = '${backendName}.${environment_.properties.defaultDomain}'

var frontDoorOnly = [
  for (range, i) in frontDoorRanges: {
    name: 'frontdoor-${i}'
    action: 'Allow'
    ipAddressRange: range
  }
]

var registries = [
  {
    server: registryLoginServer
    identity: appIdentityId
  }
]

// --- the backend ------------------------------------------------------------------------------------------------

var backendSecrets = [
  {
    name: 'jwt-secret'
    keyVaultUrl: '${appVault}jwt-secret'
    identity: appIdentityId
  }
  {
    name: 'offline-grant-signing-key'
    keyVaultUrl: '${appVault}offline-grant-signing-key'
    identity: appIdentityId
  }
  {
    name: 'platform-db-password'
    keyVaultUrl: '${appVault}platform-db-password'
    identity: appIdentityId
  }
]

var backendSettings = [
  { name: 'SPRING_PROFILES_ACTIVE', value: 'prod' }
  { name: 'JWT_SECRET', secretRef: 'jwt-secret' }
  { name: 'COOKIE_PATHPREFIX', value: '/api' }
  { name: 'POS_OFFLINE_ENABLED', value: 'true' }
  { name: 'POS_OFFLINE_GRANTSIGNINGKEY', secretRef: 'offline-grant-signing-key' }
  { name: 'APP_TENANCY_PLATFORM_URL', value: platformUrl }
  { name: 'APP_TENANCY_PLATFORM_USERNAME', value: 'pos_platform' }
  { name: 'APP_TENANCY_PLATFORM_PASSWORD', secretRef: 'platform-db-password' }
  { name: 'APP_TENANCY_PLATFORMHOSTS', value: 'localhost,${backendAddress}' }
  { name: 'APP_FORWARDED_TRUST', value: 'front-door' }
  { name: 'APP_FORWARDED_FRONTDOORID', value: frontDoorId }
  { name: 'APP_CUSTOMERS_BASEDOMAIN', value: baseDomain }
  { name: 'APP_PORTAL_ENABLED', value: 'true' }
  { name: 'APP_PORTAL_HOSTS', value: portalHost }
  { name: 'APP_PORTAL_BASEURL', value: 'https://${portalHost}' }
  { name: 'APP_PORTAL_ENTRA_TENANTID', value: tenantId }
  { name: 'APP_PORTAL_ENTRA_CLIENTID', value: portalClientId }
  { name: 'APP_SECRETS_SOURCE', value: 'key-vault' }
  { name: 'APP_SECRETS_APPVAULT', value: appVaultName }
  { name: 'AZURE_CLIENT_ID', value: appClientId }
  { name: 'APP_SSE_KEEPALIVEINTERVAL', value: '25s' }
  { name: 'LOGIN_PROTECTION_MODE', value: loginProtectionMode }
  { name: 'SECURITY_DEVICETRUST_MODE', value: deviceTrustMode }
]

// AZ-1 item 3: the probes ask /health/live (no database) at localhost, one of the backend's own addresses.
var liveProbe = {
  httpGet: {
    path: '/health/live'
    port: 8080
    httpHeaders: [
      {
        name: 'Host'
        value: 'localhost'
      }
    ]
  }
}

var backendProbes = [
  union(liveProbe, { type: 'Startup', initialDelaySeconds: 10, periodSeconds: 5, failureThreshold: 48 })
  union(liveProbe, { type: 'Liveness', periodSeconds: 15, failureThreshold: 3 })
  union(liveProbe, { type: 'Readiness', periodSeconds: 10, failureThreshold: 3 })
]

resource backend 'Microsoft.App/containerApps@2024-03-01' = {
  name: backendName
  location: location
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${appIdentityId}': {}
    }
  }
  properties: {
    environmentId: environment_.id
    workloadProfileName: 'Consumption'
    configuration: {
      activeRevisionsMode: 'Single'
      ingress: {
        external: true
        targetPort: backendIsPlaceholder ? 80 : 8080
        transport: 'auto'
        allowInsecure: false
        ipSecurityRestrictions: frontDoorOnly
      }
      registries: registries
      secrets: backendSecrets
    }
    template: {
      containers: [
        {
          name: 'backend'
          image: backendImage
          resources: {
            cpu: json(backendCpu)
            memory: backendMemory
          }
          env: backendSettings
          probes: backendIsPlaceholder ? [] : backendProbes
        }
      ]
      scale: {
        // Portal sessions are held in memory (T3-1): one replica.
        minReplicas: 1
        maxReplicas: 1
      }
    }
  }
}

// --- the frontend -----------------------------------------------------------------------------------------------

resource frontend 'Microsoft.App/containerApps@2024-03-01' = {
  name: frontendName
  location: location
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${appIdentityId}': {}
    }
  }
  properties: {
    environmentId: environment_.id
    workloadProfileName: 'Consumption'
    configuration: {
      activeRevisionsMode: 'Single'
      ingress: {
        external: true
        targetPort: frontendIsPlaceholder ? 80 : 3000
        transport: 'auto'
        allowInsecure: false
        ipSecurityRestrictions: frontDoorOnly
      }
      registries: registries
    }
    template: {
      containers: [
        {
          name: 'frontend'
          image: frontendImage
          resources: {
            cpu: json(frontendCpu)
            memory: frontendMemory
          }
          env: [
            { name: 'PORT', value: '3000' }
            { name: 'HOSTNAME', value: '0.0.0.0' }
            // The frontend also refuses requests without our Front Door's X-Azure-FDID (frontend AZ-3).
            { name: 'POS_FRONT_DOOR_ID', value: frontDoorId }
          ]
        }
      ]
      scale: {
        minReplicas: frontendMinReplicas
        maxReplicas: frontendMaxReplicas
      }
    }
  }
}

// --- the jobs ---------------------------------------------------------------------------------------------------

var jobsRegistries = [
  {
    server: registryLoginServer
    identity: jobsIdentityId
  }
]

var jobsSecrets = [
  {
    name: 'platform-db-password'
    keyVaultUrl: '${appVault}platform-db-password'
    identity: jobsIdentityId
  }
  {
    name: 'provisioner-db-login'
    keyVaultUrl: '${opsVault}provisioner-db-login'
    identity: jobsIdentityId
  }
  {
    name: 'provisioner-db-password'
    keyVaultUrl: '${opsVault}provisioner-db-password'
    identity: jobsIdentityId
  }
]

var jobsSettings = [
  { name: 'APP_TENANCY_PLATFORM_URL', value: platformUrl }
  { name: 'APP_TENANCY_PLATFORM_USERNAME', value: 'pos_platform' }
  { name: 'APP_TENANCY_PLATFORM_PASSWORD', secretRef: 'platform-db-password' }
  { name: 'APP_SECRETS_SOURCE', value: 'key-vault' }
  { name: 'APP_SECRETS_APPVAULT', value: appVaultName }
  { name: 'APP_SECRETS_OPSVAULT', value: opsVaultName }
  { name: 'AZURE_CLIENT_ID', value: jobsClientId }
]

var provisionSettings = [
  { name: 'PROVISIONING_SQL_SERVER', value: sqlServerFqdn }
  { name: 'PROVISIONING_SQL_PORT', value: '1433' }
  { name: 'PROVISIONING_SQL_OPTIONS', value: azureSqlOptions }
  { name: 'PROVISIONING_SQL_USERNAME', secretRef: 'provisioner-db-login' }
  { name: 'PROVISIONING_SQL_PASSWORD', secretRef: 'provisioner-db-password' }
  { name: 'PROVISIONING_ELASTIC_POOL', value: elasticPoolName }
]

// The backend image with another main class (as the local stack's provisioner).
var launcher = ['java', '-cp', 'app.jar']
var launcherEnd = 'org.springframework.boot.loader.launch.PropertiesLauncher'

resource migrateJob 'Microsoft.App/jobs@2024-03-01' = if (!backendIsPlaceholder) {
  name: migrateJobName
  location: location
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${jobsIdentityId}': {}
    }
  }
  properties: {
    environmentId: environment_.id
    workloadProfileName: 'Consumption'
    configuration: {
      // Started by the release pipeline before the new backend version goes live.
      triggerType: 'Manual'
      replicaTimeout: 3600
      replicaRetryLimit: 0
      manualTriggerConfig: {
        parallelism: 1
        replicaCompletionCount: 1
      }
      registries: jobsRegistries
      secrets: [jobsSecrets[0]]
    }
    template: {
      containers: [
        {
          name: 'migrate'
          image: backendImage
          command: concat(launcher, ['-Dloader.main=com.optimumscs.pos.ops.MigrateCustomersCommand', launcherEnd])
          resources: {
            cpu: json('1.0')
            memory: '2Gi'
          }
          env: jobsSettings
        }
      ]
    }
  }
}

resource provisionJob 'Microsoft.App/jobs@2024-03-01' = if (!backendIsPlaceholder) {
  name: provisionJobName
  location: location
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${jobsIdentityId}': {}
    }
  }
  properties: {
    environmentId: environment_.id
    workloadProfileName: 'Consumption'
    configuration: {
      triggerType: 'Schedule'
      // The worker's lease is 5 minutes; an overlapping run is harmless (the queue gives a request to one worker).
      replicaTimeout: 300
      replicaRetryLimit: 0
      scheduleTriggerConfig: {
        cronExpression: provisionSchedule
        parallelism: 1
        replicaCompletionCount: 1
      }
      registries: jobsRegistries
      secrets: jobsSecrets
    }
    template: {
      containers: [
        {
          name: 'provision'
          image: backendImage
          command: concat(launcher, ['-Dloader.main=com.optimumscs.pos.ops.ProvisioningWorkerCommand', launcherEnd, '--once'])
          resources: {
            cpu: json('0.5')
            memory: '1Gi'
          }
          env: concat(jobsSettings, provisionSettings)
        }
      ]
    }
  }
}

output backendAddress string = backend.properties.configuration.ingress.fqdn
output frontendAddress string = frontend.properties.configuration.ingress.fqdn
output appNames array = [backend.name, frontend.name]
output jobNames array = backendIsPlaceholder ? [] : [migrateJobName, provisionJobName]
