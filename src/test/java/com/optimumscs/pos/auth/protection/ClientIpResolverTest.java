package com.optimumscs.pos.auth.protection;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClientIpResolverTest {

    @Nested
    class WithoutTrustedProxies {
        private final ClientIpResolver resolver = new ClientIpResolver(List.of());

        @Test
        void usesRemoteAddr() {
            assertThat(resolver.resolve("203.0.113.7", null)).isEqualTo("203.0.113.7");
        }

        @Test
        void ignoresForwardedForEntirely() {
            assertThat(resolver.resolve("203.0.113.7", "198.51.100.1")).isEqualTo("203.0.113.7");
        }

        @Test
        void missingOrMalformedRemoteAddr_isNull() {
            assertThat(resolver.resolve(null, "198.51.100.1")).isNull();
            assertThat(resolver.resolve("not-an-ip", null)).isNull();
            assertThat(resolver.resolve("999.1.1.1", null)).isNull();
        }
    }

    @Nested
    class WithTrustedProxies {
        private final ClientIpResolver resolver = new ClientIpResolver(List.of("10.0.0.0/8", "2001:db8::1"));

        @Test
        void trustedPeer_takesRightMostUntrustedEntry() {
            assertThat(resolver.resolve("10.1.2.3", "198.51.100.9, 203.0.113.7")).isEqualTo("203.0.113.7");
        }

        @Test
        void trustedPeer_skipsTrustedHopsFromTheRight() {
            assertThat(resolver.resolve("10.1.2.3", "203.0.113.7, 10.9.9.9, 10.4.4.4")).isEqualTo("203.0.113.7");
        }

        @Test
        void spoofedHeaderFromUntrustedPeer_isIgnored() {
            assertThat(resolver.resolve("198.51.100.66", "1.2.3.4")).isEqualTo("198.51.100.66");
        }

        @Test
        void clientCannotInjectALeftmostAddress() {
            // The client sent "X-Forwarded-For: 6.6.6.6"; the proxy appended the real address.
            assertThat(resolver.resolve("10.1.2.3", "6.6.6.6, 203.0.113.7")).isEqualTo("203.0.113.7");
        }

        @Test
        void malformedEntry_fallsBackToPeer_ratherThanTrustingFurtherLeft() {
            assertThat(resolver.resolve("10.1.2.3", "6.6.6.6, evil.example.com")).isEqualTo("10.1.2.3");
            assertThat(resolver.resolve("10.1.2.3", "6.6.6.6, ")).isEqualTo("10.1.2.3");
        }

        @Test
        void onlyTrustedHops_fallsBackToPeer() {
            assertThat(resolver.resolve("10.1.2.3", "10.5.5.5")).isEqualTo("10.1.2.3");
        }

        @Test
        void portsAndIpv6AreHandled() {
            assertThat(resolver.resolve("10.1.2.3", "203.0.113.7:51234")).isEqualTo("203.0.113.7");
            assertThat(resolver.resolve("10.1.2.3", "[2001:DB8::42]:443")).isEqualTo("2001:db8::42");
            assertThat(resolver.resolve("2001:db8::1", "2001:db8::77")).isEqualTo("2001:db8::77");
        }

        @Test
        void blankHeader_usesPeer() {
            assertThat(resolver.resolve("10.1.2.3", "  ")).isEqualTo("10.1.2.3");
        }
    }

    @Test
    void proxyEntryValidation() {
        assertThat(ClientIpResolver.isValidProxyEntry("10.0.0.0/8")).isTrue();
        assertThat(ClientIpResolver.isValidProxyEntry("203.0.113.7")).isTrue();
        assertThat(ClientIpResolver.isValidProxyEntry("2001:db8::/32")).isTrue();
        assertThat(ClientIpResolver.isValidProxyEntry("10.0.0.0/33")).isFalse();
        assertThat(ClientIpResolver.isValidProxyEntry("proxy.internal")).isFalse();
        assertThat(ClientIpResolver.isValidProxyEntry("10.0.0.0/x")).isFalse();
        assertThat(ClientIpResolver.isValidProxyEntry(null)).isFalse();
    }

    /** AZ-1: locally (proxy-ips) the request form gives exactly the peer and X-Forwarded-For rule above. */
    @Test
    void proxyIps_theRequestForm_isTheSameRule() {
        var resolver = new ClientIpResolver(List.of("10.0.0.0/8"));
        var proxied = request("10.1.2.3");
        proxied.addHeader("X-Forwarded-For", "6.6.6.6, 203.0.113.7");
        proxied.addHeader("X-Forwarded-Host", "alpha.pos.localhost");
        assertThat(resolver.resolve(proxied)).isEqualTo("203.0.113.7");
        assertThat(resolver.isTrustedForwarder(proxied)).isTrue();
        var direct = request("198.51.100.66");
        direct.addHeader("X-Forwarded-For", "1.2.3.4");
        direct.addHeader(ClientIpResolver.FRONT_DOOR_ID_HEADER, FRONT_DOOR_ID);
        direct.addHeader(ClientIpResolver.FRONT_DOOR_CLIENT_IP_HEADER, "1.2.3.4");
        assertThat(resolver.resolve(direct)).isEqualTo("198.51.100.66");
        assertThat(resolver.isTrustedForwarder(direct)).isFalse();
        assertThat(resolver.frontDoorOnly()).isFalse();
    }

    private static final String FRONT_DOOR_ID = "6f1c2a9e-3b7d-4c55-9a1e-0d2b7c4e8f10";

    @Nested
    class WithFrontDoor {
        private final ClientIpResolver resolver =
                new ClientIpResolver(List.of(), ClientIpResolver.Trust.FRONT_DOOR, FRONT_DOOR_ID.toUpperCase());

        @Test
        void ourId_trustsItsHeaders_andItsClientIp() {
            var request = request("100.100.1.2");
            request.addHeader(ClientIpResolver.FRONT_DOOR_ID_HEADER, FRONT_DOOR_ID);
            request.addHeader(ClientIpResolver.FRONT_DOOR_CLIENT_IP_HEADER, "203.0.113.7");
            request.addHeader("X-Forwarded-For", "6.6.6.6, 203.0.113.7, 147.243.1.1");
            assertThat(resolver.isTrustedForwarder(request)).isTrue();
            assertThat(resolver.resolve(request)).isEqualTo("203.0.113.7");
            assertThat(resolver.frontDoorOnly()).isTrue();

            // Its client IP missing or malformed: the peer, never X-Forwarded-For.
            var noClientIp = request("100.100.1.2");
            noClientIp.addHeader(ClientIpResolver.FRONT_DOOR_ID_HEADER, FRONT_DOOR_ID);
            noClientIp.addHeader(ClientIpResolver.FRONT_DOOR_CLIENT_IP_HEADER, "evil.example");
            noClientIp.addHeader("X-Forwarded-For", "6.6.6.6");
            assertThat(resolver.resolve(noClientIp)).isEqualTo("100.100.1.2");
        }

        @Test
        void noIdAnotherIdOrTwoIds_trustNothing() {
            for (var ids : List.of(List.<String>of(), List.of("0d2b7c4e-3b7d-4c55-9a1e-6f1c2a9e8f10"), List.of(FRONT_DOOR_ID, "x"),
                    List.of(""))) {
                var request = request("100.100.1.2");
                ids.forEach(id -> request.addHeader(ClientIpResolver.FRONT_DOOR_ID_HEADER, id));
                request.addHeader(ClientIpResolver.FRONT_DOOR_CLIENT_IP_HEADER, "203.0.113.7");
                assertThat(resolver.isTrustedForwarder(request)).as(ids.toString()).isFalse();
                assertThat(resolver.resolve(request)).as(ids.toString()).isEqualTo("100.100.1.2");
            }
        }

        @Test
        void wrongSettings_stopStartUp_namingTheSetting() {
            assertThatThrownBy(() ->
                    new ClientIpResolver(List.of(), ClientIpResolver.Trust.FRONT_DOOR, null)).hasMessageContaining("APP_FORWARDED_FRONTDOORID");
            assertThatThrownBy(() ->
                    new ClientIpResolver(List.of(), ClientIpResolver.Trust.FRONT_DOOR, "not-a-guid")).hasMessageContaining("APP_FORWARDED_FRONTDOORID");
            assertThatThrownBy(() ->
                    new ClientIpResolver(List.of("10.0.0.0/8"), ClientIpResolver.Trust.FRONT_DOOR, FRONT_DOOR_ID)).hasMessageContaining("trusted-proxies");
            assertThatThrownBy(() -> ClientIpResolver.trust("azure")).hasMessageContaining("APP_FORWARDED_TRUST");
            assertThat(ClientIpResolver.trust(null)).isEqualTo(ClientIpResolver.Trust.PROXY_IPS);
            assertThat(ClientIpResolver.trust("Front-Door")).isEqualTo(ClientIpResolver.Trust.FRONT_DOOR);
        }
    }

    private static MockHttpServletRequest request(String peer) {
        var request = new MockHttpServletRequest("GET", "/orders");
        request.setRemoteAddr(peer);
        return request;
    }
}
