package com.optimumscs.pos.tenancy.web;

import com.optimumscs.pos.common.ErrorDto;
import com.optimumscs.pos.common.HealthController;
import com.optimumscs.pos.common.logging.RequestContextFilter;
import com.optimumscs.pos.tenancy.CustomerDirectory;
import com.optimumscs.pos.tenancy.CustomerStatus;
import com.optimumscs.pos.tenancy.HostNames;
import com.optimumscs.pos.tenancy.context.CurrentCustomer;
import com.optimumscs.pos.tenancy.context.CustomerContext;
import com.optimumscs.pos.tenancy.context.NoCurrentCustomerException;
import com.optimumscs.pos.tenancy.routing.CustomerNotServedException;
import com.optimumscs.pos.tenancy.routing.UnknownCustomerException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * T1-3: every request's customer comes from the address it was sent to, before anything else
 * touches a database (docs/2026-11-25-customer-from-address.md). Registered right after the request log filter, ahead
 * of Spring Security, the burst limit, device resolution and the JWT filter.
 *
 * <p>The host is X-Forwarded-Host from a trusted proxy, otherwise Host (as the request log line has it), normalised as
 * the customer directory stores hosts. The answers (the contract with the frontend, on every path):
 * <ul>
 *   <li>AZ-1, in Azure only (app.forwarded.trust=front-door): a request without our Front Door's id (X-Azure-FDID):
 *       404, empty body, whatever its host; except the health paths at the backend's own addresses, for the
 *       platform's probes;</li>
 *   <li>malformed host: 400, empty body;</li>
 *   <li>one of the backend's own addresses (app.tenancy.platform-hosts): /health (platform health) and AZ-1's
 *       /health/live (the probes, no database) only; any other path 404, empty body. AZ-1: never a customer's address
 *       (the base domain or under it: start-up refuses it);</li>
 *   <li>AZ-1: /health/live anywhere else: 404, empty body;</li>
 *   <li>T3-1: the vendor portal's address (app.portal.hosts, while the portal is on): no customer; /portal and
 *       /portal/** only (its API and sign-in), marked with {@link #PORTAL_ATTRIBUTE} for the portal's security
 *       chain; any other path 404, empty body;</li>
 *   <li>T3-1: /portal and /portal/** anywhere else (a customer's address, an unknown one): 404, empty body;</li>
 *   <li>unknown host, or an ARCHIVED customer: 404, empty body;</li>
 *   <li>SUSPENDED: 503 {@code CUSTOMER_SUSPENDED}; PROVISIONING or MIGRATION_FAILED: 503 {@code CUSTOMER_UNAVAILABLE};</li>
 *   <li>ACTIVE: the customer is current ({@link CustomerContext}) for the whole request, and cleared in finally.</li>
 * </ul>
 * No answer names a customer. On the way out, T1-2's exceptions are mapped the same way (a customer suspended during a
 * request); a database access with no customer is a bug, logged at ERROR and left to the usual 500.
 *
 * <p>Async dispatches (streams) run through it too, so the customer is set and cleared there as well.
 */
public class CustomerResolutionFilter extends OncePerRequestFilter {
    public static final String CUSTOMER_SUSPENDED = "CUSTOMER_SUSPENDED";
    public static final String CUSTOMER_UNAVAILABLE = "CUSTOMER_UNAVAILABLE";
    /** T3-1: TRUE on a request to the portal's address; the portal's security chain matches only these requests. */
    public static final String PORTAL_ATTRIBUTE = "pos.portal";
    static final String UNAVAILABLE_MESSAGE = "This service is temporarily unavailable.";

    private static final Logger log = LoggerFactory.getLogger(CustomerResolutionFilter.class);

    private final CustomerDirectory directory;
    private final Predicate<HttpServletRequest> trustedForwarder;
    private final boolean frontDoorOnly;
    private final Set<String> platformHosts;
    private final Set<String> portalHosts;
    private final ObjectMapper objectMapper;

    public CustomerResolutionFilter(CustomerDirectory directory, Predicate<HttpServletRequest> trustedForwarder,
                                    Collection<String> platformHosts, Collection<String> portalHosts,
                                    ObjectMapper objectMapper) {
        this(directory, trustedForwarder, false, platformHosts, portalHosts, objectMapper);
    }

    /** @param frontDoorOnly AZ-1: refuse every request that isn't from a trusted forwarder (but the probes) */
    public CustomerResolutionFilter(CustomerDirectory directory, Predicate<HttpServletRequest> trustedForwarder,
                                    boolean frontDoorOnly, Collection<String> platformHosts,
                                    Collection<String> portalHosts, ObjectMapper objectMapper) {
        this.directory = directory;
        this.trustedForwarder = trustedForwarder;
        this.frontDoorOnly = frontDoorOnly;
        this.platformHosts = normalised(platformHosts);
        this.portalHosts = normalised(portalHosts);
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var path = request.getRequestURI().substring(request.getContextPath().length());
        if (frontDoorOnly && !trustedForwarder.test(request) && !(isProbePath(path)
                && HostNames.normalise(request.getHeader("Host")).filter(platformHosts::contains).isPresent())) {
            // AZ-1: not through our Front Door; said the same way whatever the host, so nothing is learnt from it.
            empty(response, HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        var host = HostNames.normalise(RequestContextFilter.rawHost(request, trustedForwarder)).orElse(null);
        if (host == null) {
            empty(response, HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        if (platformHosts.contains(host)) {
            if (isProbePath(path)) {
                chain.doFilter(request, response);
            } else {
                empty(response, HttpServletResponse.SC_NOT_FOUND);
            }
            return;
        }
        if (portalHosts.contains(host)) {
            if (isPortalPath(path)) {
                request.setAttribute(PORTAL_ATTRIBUTE, Boolean.TRUE);
                chain.doFilter(request, response);
            } else {
                empty(response, HttpServletResponse.SC_NOT_FOUND);
            }
            return;
        }
        if (isPortalPath(path) || HealthController.LIVE_PATH.equals(path)) {
            empty(response, HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        var customer = directory.findByHost(host).orElse(null);
        if (customer == null || customer.status() != CustomerStatus.ACTIVE) {
            refuse(response, customer == null ? null : customer.status());
            return;
        }
        request.setAttribute(RequestContextFilter.TENANT_ATTRIBUTE, customer.slug());
        try (var ignored = CustomerContext.open(CurrentCustomer.of(customer))) {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException e) {
            if (!mapped(e, response)) {
                throw e;
            }
        }
    }

    /** T1-2's exceptions leaving the chain: answered as the contract says; false for anything else. */
    private boolean mapped(Exception e, HttpServletResponse response) throws IOException {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof NoCurrentCustomerException) {
                log.error("A database access with no current customer (a bug): {}", e.toString(), e);
                return false;
            }
            if (cause instanceof UnknownCustomerException || cause instanceof CustomerNotServedException) {
                if (response.isCommitted()) {
                    return false;
                }
                response.reset();
                refuse(response, cause instanceof CustomerNotServedException notServed ? notServed.status() : null);
                return true;
            }
        }
        return false;
    }

    /** The answer for a customer that isn't served: null (unknown) or its status. */
    private void refuse(HttpServletResponse response, CustomerStatus status) throws IOException {
        if (status == null || status == CustomerStatus.ARCHIVED) {
            empty(response, HttpServletResponse.SC_NOT_FOUND);
        } else if (status == CustomerStatus.SUSPENDED) {
            error(response, CUSTOMER_SUSPENDED);
        } else {
            error(response, CUSTOMER_UNAVAILABLE);
        }
    }

    private static Set<String> normalised(Collection<String> hosts) {
        return hosts.stream().map(HostNames::normalise).flatMap(java.util.Optional::stream)
                .collect(Collectors.toUnmodifiableSet());
    }

    /** The paths answered at the backend's own addresses: platform health and (AZ-1) liveness. */
    static boolean isProbePath(String path) {
        return "/health".equals(path) || HealthController.LIVE_PATH.equals(path);
    }

    /**
     * AZ-1: the backend's own addresses are never a customer's: not the base domain (app.customers.base-domain) nor an
     * address under it. Refused at start-up, naming the setting and the address (not a secret).
     */
    static void requireNoCustomerAddress(Collection<String> platformHosts, String baseDomain) {
        var base = HostNames.normalise(baseDomain).orElse(null);
        if (base == null) {
            return;
        }
        for (var host : normalised(platformHosts)) {
            if (host.equals(base) || host.endsWith("." + base)) {
                throw new IllegalStateException("app.tenancy.platform-hosts (APP_TENANCY_PLATFORMHOSTS) must not hold a "
                        + "customer's address: " + host + " is under app.customers.base-domain " + base);
            }
        }
    }

    /** T3-1: the portal's paths: its API and its sign-in endpoints. */
    static boolean isPortalPath(String path) {
        return path.equals("/portal") || path.startsWith("/portal/");
    }

    private static void empty(HttpServletResponse response, int status) {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setContentLength(0);
    }

    private void error(HttpServletResponse response, String code) throws IOException {
        var body = objectMapper.writeValueAsBytes(new ErrorDto(UNAVAILABLE_MESSAGE, code));
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }
}
