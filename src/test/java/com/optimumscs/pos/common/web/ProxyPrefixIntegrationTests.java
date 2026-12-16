package com.optimumscs.pos.common.web;

import com.optimumscs.pos.support.AuthTestHelper;
import com.optimumscs.pos.support.ClockTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Production's prefix: Spring Security and MVC see the path without /api. A 401 alone would prove nothing (security
 * refuses an unknown path too), so the protected endpoint is also called with a token: 200, where an unstripped path
 * would be 404. The public endpoint's 200 shows security's permitAll matched the stripped path.
 */
@SpringBootTest(properties = "cookie.path-prefix=/api")
@AutoConfigureMockMvc
@Import(ClockTestConfig.class)
class ProxyPrefixIntegrationTests {
    @Autowired
    private MockMvc mockMvc;

    @Test
    void aProtectedEndpoint_withThePrefix_is401WithoutAToken_and200WithOne() throws Exception {
        mockMvc.perform(get("/api/orders/today")).andExpect(status().isUnauthorized());
        var token = AuthTestHelper.loginAsAdmin(mockMvc);
        mockMvc.perform(get("/api/orders/today").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
    }

    @Test
    void aPublicEndpoint_withAndWithoutThePrefix_is200() throws Exception {
        for (var path : new String[] {"/api/menu/today", "/menu/today"}) {
            mockMvc.perform(get(path)).andExpect(status().isOk());
        }
    }
}
