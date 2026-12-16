package com.optimumscs.pos.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Removes the proxy's path prefix (cookie.path-prefix, /api) when the proxy left it on: /api/portal/me is handled
 * as /portal/me, as Caddy's handle_path does locally. Front Door's rewrite rule didn't reach production, so the
 * backend no longer depends on it; a path without the prefix (/health/live at the app's own address, or one the proxy
 * already stripped) passes unchanged. An empty prefix turns the filter off.
 */
public class ProxyPrefixFilter extends OncePerRequestFilter {
    private final String prefix;

    public ProxyPrefixFilter(String prefix) {
        this.prefix = prefix == null ? "" : prefix.trim();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var path = request.getRequestURI().substring(request.getContextPath().length());
        if (prefix.isEmpty() || !(path.equals(prefix) || path.startsWith(prefix + "/"))) {
            chain.doFilter(request, response);
            return;
        }
        var stripped = path.length() == prefix.length() ? "/" : path.substring(prefix.length());
        var uri = request.getContextPath() + stripped;
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override
            public String getRequestURI() {
                return uri;
            }

            @Override
            public StringBuffer getRequestURL() {
                var url = super.getRequestURL();
                return new StringBuffer(url.substring(0, url.length() - super.getRequestURI().length()) + uri);
            }

            @Override
            public String getServletPath() {
                // The dispatcher servlet is mapped to /, so its servlet path is the whole path.
                return path.equals(super.getServletPath()) ? stripped : super.getServletPath();
            }
        }, response);
    }
}
