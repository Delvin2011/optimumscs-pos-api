package com.optimumscs.pos.common.logging;

import com.optimumscs.pos.auth.protection.ClientIpResolver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.util.List;

/**
 * T0-1: registers {@link RequestContextFilter} ahead of Spring Security (order -100). The bean is not
 * named requestContextFilter: Spring MVC already has a bean of that name. The host in the request line trusts
 * X-Forwarded-Host only from the proxies login protection trusts (T1-L0).
 */
@Configuration
public class LoggingConfig {
    static final int REQUEST_CONTEXT_FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

    @Bean
    public FilterRegistrationBean<RequestContextFilter> requestLogContextFilter(
            @Value("${logging.request.skip-paths:/health,/health/live,/**/stream}") List<String> skipPaths,
            ClientIpResolver clientIpResolver) {
        var registration = new FilterRegistrationBean<>(
                new RequestContextFilter(skipPaths, clientIpResolver::isTrustedForwarder));
        registration.setOrder(REQUEST_CONTEXT_FILTER_ORDER);
        registration.addUrlPatterns("/*");
        return registration;
    }
}
