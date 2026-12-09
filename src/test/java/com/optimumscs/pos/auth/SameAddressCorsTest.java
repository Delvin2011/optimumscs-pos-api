package com.optimumscs.pos.auth;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.cors.CorsConfiguration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AZ-1: the allowed origin is the request's own address: https and exactly the host the customer is found from (a
 * trusted forwarder's X-Forwarded-Host, otherwise Host), never another customer's, a look-alike, a sub-address or http;
 * the listed origins still apply; in Azure only exact https origins may be listed.
 */
class SameAddressCorsTest {
    private static final String PROXY = "172.30.0.10";

    private final SameAddressCors cors = new SameAddressCors(listed(List.of()), r -> PROXY.equals(r.getRemoteAddr()));

    @Test
    void theRequestsOwnAddress_isAllowed_andNothingElse() {
        var config = cors.getCorsConfiguration(request("Alpha.pos.optimumscs.com", null, "100.100.1.2"));
        assertThat(config.checkOrigin("https://alpha.pos.optimumscs.com")).isNotNull();
        for (var other : List.of("https://bravo.pos.optimumscs.com", "http://alpha.pos.optimumscs.com",
                "https://x.alpha.pos.optimumscs.com", "https://alpha.pos.optimumscs.com.evil.example",
                "https://alpha.pos.optimumscs.com:8443", "https://pos.optimumscs.com", "null")) {
            assertThat(config.checkOrigin(other)).as(other).isNull();
        }
        // With a port in the address, that port only.
        var withPort = cors.getCorsConfiguration(request("demo.pos.localhost:8443", null, "100.100.1.2"));
        assertThat(withPort.checkOrigin("https://demo.pos.localhost:8443")).isNotNull();
        assertThat(withPort.checkOrigin("https://demo.pos.localhost")).isNull();
    }

    @Test
    void theForwardedHost_countsOnlyFromATrustedForwarder() {
        var proxied = cors.getCorsConfiguration(request("backend:8080", "alpha.pos.localhost", PROXY));
        assertThat(proxied.checkOrigin("https://alpha.pos.localhost")).isNotNull();
        var forged = cors.getCorsConfiguration(request("backend:8080", "alpha.pos.localhost", "10.9.9.9"));
        assertThat(forged.checkOrigin("https://alpha.pos.localhost")).isNull();
    }

    @Test
    void anOddHost_addsNothing_andTheListStillApplies() {
        var withList = new SameAddressCors(listed(List.of("https://*.pos.localhost")), r -> false);
        for (var host : new String[]{"a b", "alpha.pos.localhost/x", "-alpha", "evil@alpha", ""}) {
            var config = withList.getCorsConfiguration(request(host, null, "100.100.1.2"));
            assertThat(config.getAllowedOrigins()).as(host).isNullOrEmpty();
            assertThat(config.checkOrigin("https://demo.pos.localhost")).as(host).isNotNull();
        }
    }

    @Test
    void inAzure_onlyExactHttpsOrigins_mayBeListed() {
        SameAddressCors.requireExactHttpsOrigins(List.of());
        SameAddressCors.requireExactHttpsOrigins(List.of("https://admin-tools.optimumscs.com"));
        for (var bad : List.of("https://*.pos.optimumscs.com", "http://pos.optimumscs.com", "*")) {
            assertThatThrownBy(() -> SameAddressCors.requireExactHttpsOrigins(List.of(bad)))
                    .as(bad).hasMessageContaining("CORS_ALLOWED_ORIGINS");
        }
    }

    private static CorsConfiguration listed(List<String> origins) {
        var config = new CorsConfiguration();
        config.setAllowedOriginPatterns(origins);
        config.setAllowCredentials(true);
        return config;
    }

    private static MockHttpServletRequest request(String host, String forwardedHost, String peer) {
        var request = new MockHttpServletRequest("POST", "/auth/login");
        request.addHeader("Host", host);
        if (forwardedHost != null) {
            request.addHeader("X-Forwarded-Host", forwardedHost);
        }
        request.setRemoteAddr(peer);
        return request;
    }
}
