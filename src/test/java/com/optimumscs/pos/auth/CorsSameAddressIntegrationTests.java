package com.optimumscs.pos.auth;

import com.optimumscs.pos.support.tenancy.MultiCustomerIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * AZ-1: CORS in Azure, with no list: through our Front Door, a sign-in POST whose Origin is the customer's own address
 * reaches sign-in (401, a made-up account); another customer's address, http, a look-alike or a sub-address is refused
 * (403) before sign-in. A preflight from the own address is answered for exactly that origin, with credentials.
 * Shares FrontDoorTrustIntegrationTests' context (the same settings).
 */
@TestPropertySource(properties = {"app.forwarded.trust=front-door",
        "app.forwarded.front-door-id=" + CorsSameAddressIntegrationTests.FRONT_DOOR_ID,
        "app.tenancy.platform-hosts=localhost," + CorsSameAddressIntegrationTests.ORIGIN})
class CorsSameAddressIntegrationTests extends MultiCustomerIntegrationTest {
    /** The same values as FrontDoorTrustIntegrationTests, so the two share one context. */
    static final String FRONT_DOOR_ID = "6f1c2a9e-3b7d-4c55-9a1e-0d2b7c4e8f10";
    static final String ORIGIN = "pos-backend.example.azurecontainerapps.io";
    private static final String ALPHA = "alpha.pos.localhost";

    @Autowired
    private MockMvc mvc;

    @Test
    void theCustomersOwnAddress_isAllowed_andNoOtherOrigin() throws Exception {
        assertThat(signIn("https://" + ALPHA)).isEqualTo(401);
        for (var other : List.of("https://bravo.pos.localhost", "http://" + ALPHA, "https://" + ALPHA + ".evil.example",
                "https://x." + ALPHA, "https://evil.example")) {
            assertThat(signIn(other)).as(other).isEqualTo(403);
        }
    }

    @Test
    void aPreflight_fromTheOwnAddress_isAnsweredForThatOriginOnly() throws Exception {
        var response = mvc.perform(viaFrontDoor(options("/auth/login"))
                        .header("Origin", "https://" + ALPHA)
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "content-type"))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("https://" + ALPHA);
        assertThat(response.getHeader("Access-Control-Allow-Credentials")).isEqualTo("true");
    }

    private int signIn(String origin) throws Exception {
        return mvc.perform(viaFrontDoor(post("/auth/login")).header("Origin", origin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody@example.test\",\"password\":\"not-a-password\"}"))
                .andReturn().getResponse().getStatus();
    }

    private static MockHttpServletRequestBuilder viaFrontDoor(MockHttpServletRequestBuilder request) {
        return request.header("Host", CorsSameAddressIntegrationTests.ORIGIN).header("X-Forwarded-Host", ALPHA)
                .header("X-Azure-FDID", CorsSameAddressIntegrationTests.FRONT_DOOR_ID)
                .header("X-Azure-ClientIP", "203.0.113.78");
    }
}
