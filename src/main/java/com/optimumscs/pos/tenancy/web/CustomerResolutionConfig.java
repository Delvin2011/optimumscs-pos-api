package com.optimumscs.pos.tenancy.web;

import com.optimumscs.pos.auth.protection.ClientIpResolver;
import com.optimumscs.pos.tenancy.CustomerDirectory;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.util.List;

/**
 * T1-3: registers {@link CustomerResolutionFilter} right after the request log filter
 * (HIGHEST_PRECEDENCE + 10), so before Spring Security and every filter that reads a database.
 */
@Configuration(proxyBeanMethods = false)
public class CustomerResolutionConfig {
    static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 11;

    @Bean
    public FilterRegistrationBean<CustomerResolutionFilter> customerResolutionFilter(
            CustomerDirectory directory, ClientIpResolver clientIpResolver, ObjectMapper objectMapper,
            @Value("${app.tenancy.platform-hosts:localhost,127.0.0.1}") List<String> platformHosts,
            // T3-1: the portal's address(es); none while the portal is off, so its host is then just unknown (404).
            @Value("${app.portal.enabled:false}") boolean portalEnabled,
            @Value("${app.portal.hosts:}") List<String> portalHosts,
            // AZ-1: the backend's own addresses are never under the customers' base domain.
            @Value("${app.customers.base-domain:pos.localhost}") String baseDomain) {
        CustomerResolutionFilter.requireNoCustomerAddress(platformHosts, baseDomain);
        var registration = new FilterRegistrationBean<>(
                new CustomerResolutionFilter(directory, clientIpResolver::isTrustedForwarder,
                        clientIpResolver.frontDoorOnly(), platformHosts, portalEnabled ? portalHosts : List.of(), objectMapper));
        registration.setOrder(ORDER);
        registration.addUrlPatterns("/*");
        registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC);
        return registration;
    }
}
