package com.optimumscs.pos.auth;

import com.optimumscs.pos.common.logging.RequestContextFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;

import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * AZ-1: the customer API's CORS. The app and the API share one address, but the browser sends its Origin on a POST even
 * on its own site, and behind the gateway the backend sees itself as another address, so it treats the request as
 * cross-origin. So the origin allowed is the request's own address: {@code https://} plus the host the customer was
 * found from (X-Forwarded-Host from a trusted forwarder, otherwise Host: {@link RequestContextFilter#rawHost}). Every
 * customer, created at any time, is covered with no list, and a page at one customer's address can't call another
 * customer's API with credentials. https only; the host must be a plain host name with an optional port.
 *
 * <p>The listed origins (cors.allowed-origins, CORS_ALLOWED_ORIGINS; patterns allowed, as locally) are allowed as well.
 * In Azure the list is left empty; with app.forwarded.trust=front-door it may hold exact https origins only
 * ({@link #requireExactHttpsOrigins}).
 */
final class SameAddressCors implements CorsConfigurationSource {
    /** A host name or IPv4 address with an optional port, as the request log accepts it. */
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,252})(:[0-9]{1,5})?");

    private final CorsConfiguration listed;
    private final Predicate<HttpServletRequest> trustedForwarder;

    SameAddressCors(CorsConfiguration listed, Predicate<HttpServletRequest> trustedForwarder) {
        this.listed = listed;
        this.trustedForwarder = trustedForwarder;
    }

    @Override
    public CorsConfiguration getCorsConfiguration(HttpServletRequest request) {
        var host = RequestContextFilter.rawHost(request, trustedForwarder);
        if (host == null || !HOST.matcher(host).matches()) {
            return listed;
        }
        var cors = new CorsConfiguration(listed);
        cors.addAllowedOrigin("https://" + host.toLowerCase(Locale.ROOT));
        return cors;
    }

    /** AZ-1: in Azure only exact https origins may be listed (no pattern, no http); start-up names the setting. */
    static void requireExactHttpsOrigins(Iterable<String> origins) {
        for (var origin : origins) {
            if (origin.contains("*") || !origin.startsWith("https://")) {
                throw new IllegalStateException("cors.allowed-origins (CORS_ALLOWED_ORIGINS) may hold only exact https origins "
                        + "when app.forwarded.trust is front-door (leave it empty: a customer's own address is always "
                        + "allowed), not '" + origin + "'");
            }
        }
    }
}
