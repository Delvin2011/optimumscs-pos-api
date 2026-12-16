package com.optimumscs.pos.common.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/** {@link ProxyPrefixFilter} first of all, so logging, customer resolution and security see the path without /api. */
@Configuration
public class ProxyPrefixConfig {
    @Bean
    public FilterRegistrationBean<ProxyPrefixFilter> proxyPrefixFilter(@Value("${cookie.path-prefix:}") String prefix) {
        var registration = new FilterRegistrationBean<>(new ProxyPrefixFilter(prefix));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/*");
        return registration;
    }
}
