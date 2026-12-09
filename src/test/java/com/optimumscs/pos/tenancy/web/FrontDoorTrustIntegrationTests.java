package com.optimumscs.pos.tenancy.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.optimumscs.pos.common.logging.RequestContextFilter;
import com.optimumscs.pos.support.tenancy.MultiCustomerFixture;
import com.optimumscs.pos.support.tenancy.MultiCustomerIntegrationTest;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AZ-1: in Azure (app.forwarded.trust=front-door) only requests carrying our Front Door's id are served. With it, the
 * forwarded host decides the customer (and the request log's host) and X-Azure-ClientIP is login protection's client IP;
 * without it, or with another profile's id, every path answers 404 with an empty body, except /health at the backend's
 * own addresses (the platform's probes). The local rule (proxy-ips) is the rest of the suite.
 */
@TestPropertySource(properties = {"app.forwarded.trust=front-door",
        "app.forwarded.front-door-id=" + FrontDoorTrustIntegrationTests.FRONT_DOOR_ID,
        "app.tenancy.platform-hosts=localhost," + FrontDoorTrustIntegrationTests.ORIGIN})
class FrontDoorTrustIntegrationTests extends MultiCustomerIntegrationTest {
    static final String FRONT_DOOR_ID = "6f1c2a9e-3b7d-4c55-9a1e-0d2b7c4e8f10";
    static final String ORIGIN = "pos-backend.example.azurecontainerapps.io";
    private static final String CLIENT_IP = "203.0.113.77";

    @Autowired
    private MockMvc mvc;

    @Test
    void withOurId_theForwardedHostPicksTheCustomer_andItsClientIpIsUsed() throws Exception {
        var email = "az1." + UUID.randomUUID() + "@example.test";
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        var logger = (Logger) LoggerFactory.getLogger(RequestContextFilter.class);
        logger.addAppender(logged);
        try {
            var response = mvc.perform(viaFrontDoor(signIn(email), ORIGIN, FRONT_DOOR_ID)).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(401);
        } finally {
            logger.detachAppender(logged);
        }

        var fixture = MultiCustomerFixture.get();
        assertThat(fixture.direct("alpha").queryForList("SELECT [client_ip] FROM [login_attempts] WHERE [identifier] = ?",
                String.class, email)).containsExactly(CLIENT_IP);
        assertThat(fixture.direct("bravo").queryForObject("SELECT COUNT(*) FROM [login_attempts] WHERE [identifier] = ?",
                Integer.class, email)).isZero();
        assertThat(logged.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("/auth/login").contains("host=alpha.pos.localhost"));
    }

    @Test
    void withoutOurId_everythingIs404Empty_butTheProbesAtTheBackendsOwnAddress() throws Exception {
        for (var id : new String[]{null, "0d2b7c4e-3b7d-4c55-9a1e-6f1c2a9e8f10"}) {
            for (var path : new String[]{"/public/branding", "/health", "/orders", "/portal/me"}) {
                for (var host : new String[]{"alpha.pos.localhost", ORIGIN}) {
                    if (path.equals("/health") && host.equals(ORIGIN)) {
                        continue; // the probe: below
                    }
                    var response = mvc.perform(viaFrontDoor(get(path), host, id)).andReturn().getResponse();
                    assertThat(response.getStatus()).as(id + " " + host + path).isEqualTo(404);
                    assertThat(response.getContentAsByteArray()).as(id + " " + host + path).isEmpty();
                }
            }
            var signIn = mvc.perform(viaFrontDoor(signIn("nobody@example.test"), ORIGIN, id)).andReturn().getResponse();
            assertThat(signIn.getStatus()).isEqualTo(404);
        }
        // The platform's probes: /health at the backend's own addresses, with no id, answers platform health.
        for (var host : new String[]{ORIGIN, "localhost:8080"}) {
            var response = mvc.perform(get("/health").header("Host", host)).andReturn().getResponse();
            assertThat(response.getStatus()).as(host).isEqualTo(200);
            assertThat(response.getContentAsString()).as(host).contains("customerPools");
        }
        // With the id, a customer's /health is its own (no pool counts).
        var customerHealth = mvc.perform(viaFrontDoor(get("/health"), ORIGIN, FRONT_DOOR_ID)).andReturn().getResponse();
        assertThat(customerHealth.getStatus()).isEqualTo(200);
        assertThat(customerHealth.getContentAsString()).doesNotContain("customerPools");
    }

    /**
     * AZ-1: the probes' liveness path. Container Apps' probes send Host: localhost (set in AZ-2), Front Door's the
     * origin's own address; neither carries the id. No database is asked, so it answers while SQL is down; it is no-store
     * and has no request log line. At a customer's address, even through Front Door, it is 404.
     */
    @Test
    void healthLive_answersTheProbes_withoutADatabase() throws Exception {
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        var logger = (Logger) LoggerFactory.getLogger(RequestContextFilter.class);
        logger.addAppender(logged);
        try {
            for (var host : new String[]{"localhost", ORIGIN}) {
                var response = mvc.perform(get("/health/live").header("Host", host)).andReturn().getResponse();
                assertThat(response.getStatus()).as(host).isEqualTo(200);
                assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
                assertThat(response.getContentAsString()).contains("\"status\":\"UP\"").contains("serverTimeUtc")
                        .doesNotContain("customerPools");
            }
        } finally {
            logger.detachAppender(logged);
        }
        assertThat(logged.list).noneSatisfy(event -> assertThat(event.getFormattedMessage()).contains("/health/live"));
        var atCustomer = mvc.perform(viaFrontDoor(get("/health/live"), ORIGIN, FRONT_DOOR_ID)).andReturn().getResponse();
        assertThat(atCustomer.getStatus()).isEqualTo(404);
        assertThat(atCustomer.getContentAsByteArray()).isEmpty();
    }

    private static MockHttpServletRequestBuilder signIn(String email) {
        return post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"not-a-password\"}");
    }

    /**
     * As Front Door forwards a browser at alpha.pos.localhost: the origin's own address as Host (or, sent past Front
     * Door, any host), the browser's in X-Forwarded-Host, the client's IP; and the id, when given.
     */
    private static MockHttpServletRequestBuilder viaFrontDoor(MockHttpServletRequestBuilder request, String host, String id) {
        request.header("Host", host).header("X-Forwarded-Host", "alpha.pos.localhost")
                .header("X-Forwarded-For", "6.6.6.6, " + CLIENT_IP).header("X-Azure-ClientIP", CLIENT_IP)
                .with(r -> {
                    r.setRemoteAddr("100.100.1.2");
                    return r;
                });
        if (id != null) {
            request.header("X-Azure-FDID", id);
        }
        return request;
    }
}
