// AZ-2 Front Door routing for one environment, in the shared resource group: the endpoint, the wildcard custom domain
// with an AFD managed certificate (its _dnsauth TXT record and the wildcard CNAME in the existing DNS zone), the
// backend and frontend origin groups, and the routes, as Caddy does locally:
//   https://<canteen or admin>.<base domain>/api/*  -> backend, /api removed, no caching, no compression
//   https://<canteen or admin>.<base domain>/*      -> frontend
// HTTPS only; HTTP is redirected. Each origin is reached at its own Container Apps address.

param env string
param profileName string
@description('The existing DNS zone, e.g. optimumscs.co.za.')
param zoneName string
@description('The customers\' base domain: the zone itself or a name under it (prod: pos.optimumscs.co.za).')
param baseDomain string
param backendAddress string
param frontendAddress string

// Record names relative to the zone: '' for the zone itself, '.uat' for uat.<zone>.
var relative = baseDomain == zoneName ? '' : '.${substring(baseDomain, 0, length(baseDomain) - length(zoneName) - 1)}'

resource profile 'Microsoft.Cdn/profiles@2024-02-01' existing = {
  name: profileName
}

resource zone 'Microsoft.Network/dnsZones@2018-05-01' existing = {
  name: zoneName
}

resource endpoint 'Microsoft.Cdn/profiles/afdEndpoints@2024-02-01' = {
  parent: profile
  name: 'pos-${env}'
  location: 'global'
  properties: {
    enabledState: 'Enabled'
  }
}

resource domain 'Microsoft.Cdn/profiles/customDomains@2024-02-01' = {
  parent: profile
  name: 'wildcard-${replace(baseDomain, '.', '-')}'
  properties: {
    hostName: '*.${baseDomain}'
    tlsSettings: {
      certificateType: 'ManagedCertificate'
      minimumTlsVersion: 'TLS12'
    }
    azureDnsZone: {
      id: zone.id
    }
  }
}

resource validation 'Microsoft.Network/dnsZones/TXT@2018-05-01' = {
  parent: zone
  name: '_dnsauth${relative}'
  properties: {
    TTL: 3600
    TXTRecords: [
      {
        value: [domain.properties.validationProperties.validationToken]
      }
    ]
  }
}

resource wildcard 'Microsoft.Network/dnsZones/CNAME@2018-05-01' = {
  parent: zone
  name: '*${relative}'
  properties: {
    TTL: 3600
    CNAMERecord: {
      cname: endpoint.properties.hostName
    }
  }
}

resource backendGroup 'Microsoft.Cdn/profiles/originGroups@2024-02-01' = {
  parent: profile
  name: 'og-pos-${env}-backend'
  properties: {
    loadBalancingSettings: {
      sampleSize: 4
      successfulSamplesRequired: 3
      additionalLatencyInMilliseconds: 50
    }
    // AZ-1: /health/live at the backend's own address (no database).
    healthProbeSettings: {
      probePath: '/health/live'
      probeRequestType: 'GET'
      probeProtocol: 'Https'
      probeIntervalInSeconds: 100
    }
    sessionAffinityState: 'Disabled'
  }
}

resource backendOrigin 'Microsoft.Cdn/profiles/originGroups/origins@2024-02-01' = {
  parent: backendGroup
  name: 'backend'
  properties: {
    hostName: backendAddress
    originHostHeader: backendAddress
    httpPort: 80
    httpsPort: 443
    priority: 1
    weight: 1000
    enabledState: 'Enabled'
    enforceCertificateNameCheck: true
  }
}

resource frontendGroup 'Microsoft.Cdn/profiles/originGroups@2024-02-01' = {
  parent: profile
  name: 'og-pos-${env}-frontend'
  properties: {
    loadBalancingSettings: {
      sampleSize: 4
      successfulSamplesRequired: 3
      additionalLatencyInMilliseconds: 50
    }
    healthProbeSettings: {
      // Front Door's probes don't carry X-Azure-FDID, so the frontend's / answers 404 (frontend AZ-3).
      probePath: '/pos/login'
      probeRequestType: 'HEAD'
      probeProtocol: 'Https'
      probeIntervalInSeconds: 100
    }
    sessionAffinityState: 'Disabled'
  }
}

resource frontendOrigin 'Microsoft.Cdn/profiles/originGroups/origins@2024-02-01' = {
  parent: frontendGroup
  name: 'frontend'
  properties: {
    hostName: frontendAddress
    originHostHeader: frontendAddress
    httpPort: 80
    httpsPort: 443
    priority: 1
    weight: 1000
    enabledState: 'Enabled'
    enforceCertificateNameCheck: true
  }
}

// Removes /api, as Caddy's handle_path does: /api/auth/login reaches the backend as /auth/login. Production showed it
// can fail to apply, so the backend strips /api itself as well (ProxyPrefixFilter); this rule is then a no-op extra.
resource stripApi 'Microsoft.Cdn/profiles/ruleSets@2024-02-01' = {
  parent: profile
  name: 'stripapi${env}'
}

resource stripApiRule 'Microsoft.Cdn/profiles/ruleSets/rules@2024-02-01' = {
  parent: stripApi
  name: 'stripapi'
  properties: {
    order: 1
    conditions: []
    actions: [
      {
        name: 'UrlRewrite'
        parameters: {
          typeName: 'DeliveryRuleUrlRewriteActionParameters'
          sourcePattern: '/api/'
          destination: '/'
          preserveUnmatchedPath: true
        }
      }
    ]
    matchProcessingBehavior: 'Continue'
  }
}

// No cacheConfiguration: nothing is cached and nothing compressed.
resource apiRoute 'Microsoft.Cdn/profiles/afdEndpoints/routes@2024-02-01' = {
  parent: endpoint
  name: 'api'
  properties: {
    customDomains: [
      {
        id: domain.id
      }
    ]
    originGroup: {
      id: backendGroup.id
    }
    ruleSets: [
      {
        id: stripApi.id
      }
    ]
    supportedProtocols: ['Http', 'Https']
    patternsToMatch: ['/api/*']
    forwardingProtocol: 'HttpsOnly'
    httpsRedirect: 'Enabled'
    linkToDefaultDomain: 'Disabled'
  }
  dependsOn: [backendOrigin, stripApiRule]
}

resource appRoute 'Microsoft.Cdn/profiles/afdEndpoints/routes@2024-02-01' = {
  parent: endpoint
  name: 'app'
  properties: {
    customDomains: [
      {
        id: domain.id
      }
    ]
    originGroup: {
      id: frontendGroup.id
    }
    supportedProtocols: ['Http', 'Https']
    patternsToMatch: ['/*']
    forwardingProtocol: 'HttpsOnly'
    httpsRedirect: 'Enabled'
    linkToDefaultDomain: 'Disabled'
  }
  dependsOn: [frontendOrigin]
}

output endpointHostName string = endpoint.properties.hostName
output customDomainName string = domain.name
