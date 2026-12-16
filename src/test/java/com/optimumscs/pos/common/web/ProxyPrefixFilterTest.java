package com.optimumscs.pos.common.web;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** The /api prefix is removed when the proxy left it on, and only then. */
class ProxyPrefixFilterTest {

    private static HttpServletRequest seen(String prefix, String path) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.setServletPath(path);
        request.setServerName("admin.pos.example");
        var seen = new AtomicReference<HttpServletRequest>();
        new ProxyPrefixFilter(prefix).doFilter(request, new MockHttpServletResponse(),
                (req, res) -> seen.set((HttpServletRequest) req));
        return seen.get();
    }

    @Test
    void aPrefixedPath_reachesTheAppWithoutIt() throws Exception {
        var request = seen("/api", "/api/portal/login/oauth2/code/entra");
        assertThat(request.getRequestURI()).isEqualTo("/portal/login/oauth2/code/entra");
        assertThat(request.getServletPath()).isEqualTo("/portal/login/oauth2/code/entra");
        assertThat(request.getRequestURL()).hasToString("http://admin.pos.example/portal/login/oauth2/code/entra");
        assertThat(seen("/api", "/api").getRequestURI()).isEqualTo("/");
    }

    @Test
    void otherPaths_andAnEmptyPrefix_passUnchanged() throws Exception {
        for (var path : new String[] {"/health/live", "/apiary", "/portal/me"}) {
            assertThat(seen("/api", path).getRequestURI()).isEqualTo(path);
        }
        assertThat(seen("", "/api/portal/me").getRequestURI()).isEqualTo("/api/portal/me");
    }
}
