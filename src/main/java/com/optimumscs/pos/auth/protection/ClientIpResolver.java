package com.optimumscs.pos.auth.protection;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Works out the client IP for login protection (decision D7).
 *
 * <p>By default the client IP is {@code request.getRemoteAddr()}. Only when the direct peer is a
 * configured trusted proxy is X-Forwarded-For used: the right-most entry that is not itself a
 * trusted proxy. Entries further left are written by the client and can be forged, so the search
 * stops at the first malformed entry and falls back to the peer address. Nothing here performs a
 * DNS lookup: only IP literals are ever passed to {@link IpAddressMatcher}.
 *
 * <p>AZ-1: whose forwarded headers are believed is chosen by {@code app.forwarded.trust} (APP_FORWARDED_TRUST):
 * <ul>
 *   <li>{@code proxy-ips} (the default; locally, Caddy): the rule above, a peer in
 *       security.login-protection.trusted-proxies;</li>
 *   <li>{@code front-door} (Azure): requests reach the app through Container Apps' own router, so the peer address says
 *       nothing. A request is from our Front Door only when it carries exactly one {@value #FRONT_DOOR_ID_HEADER} equal
 *       to {@code app.forwarded.front-door-id} (APP_FORWARDED_FRONTDOORID). Only then are its X-Forwarded-Host and its
 *       {@value #FRONT_DOOR_CLIENT_IP_HEADER} (the client IP) believed; otherwise the peer address is the client IP,
 *       and the customer filter answers 404 (docs/2026-12-09-azure-readiness.md).</li>
 * </ul>
 */
@Component
public class ClientIpResolver {
    static final int MAX_IP_LENGTH = 45;
    public static final String FRONT_DOOR_ID_HEADER = "X-Azure-FDID";
    public static final String FRONT_DOOR_CLIENT_IP_HEADER = "X-Azure-ClientIP";
    private static final Pattern IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final Pattern IPV6_CHARS = Pattern.compile("^[0-9a-fA-F:.]+$");
    private static final Pattern GUID = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    /** AZ-1: whose forwarded headers are believed. */
    public enum Trust { PROXY_IPS, FRONT_DOOR }

    private final List<IpAddressMatcher> trustedProxies;
    private final Trust trust;
    private final String frontDoorId;

    @org.springframework.beans.factory.annotation.Autowired
    public ClientIpResolver(LoginProtectionProperties properties,
                            @Value("${app.forwarded.trust:proxy-ips}") String trust,
                            @Value("${app.forwarded.front-door-id:}") String frontDoorId) {
        this(properties.getTrustedProxies(), trust(trust), frontDoorId);
    }

    ClientIpResolver(List<String> trustedProxies) {
        this(trustedProxies, Trust.PROXY_IPS, null);
    }

    /** AZ-1: a wrong combination stops start-up, naming the setting. */
    ClientIpResolver(List<String> trustedProxies, Trust trust, String frontDoorId) {
        this.trustedProxies = trustedProxies.stream().map(String::trim).map(IpAddressMatcher::new).toList();
        this.trust = trust;
        this.frontDoorId = frontDoorId == null ? null : frontDoorId.trim();
        if (trust == Trust.FRONT_DOOR) {
            if (this.frontDoorId == null || !GUID.matcher(this.frontDoorId).matches()) {
                throw new IllegalStateException("app.forwarded.front-door-id (APP_FORWARDED_FRONTDOORID) must be this Front "
                        + "Door profile's id, a GUID, when app.forwarded.trust is front-door");
            }
            if (!this.trustedProxies.isEmpty()) {
                throw new IllegalStateException("security.login-protection.trusted-proxies must be empty when "
                        + "app.forwarded.trust is front-door: only the Front Door id is trusted");
            }
        }
    }

    static Trust trust(String setting) {
        var value = setting == null ? "" : setting.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "", "proxy-ips" -> Trust.PROXY_IPS;
            case "front-door" -> Trust.FRONT_DOOR;
            default -> throw new IllegalStateException("app.forwarded.trust (APP_FORWARDED_TRUST) must be proxy-ips or "
                    + "front-door, not '" + setting.trim() + "'");
        };
    }

    /** AZ-1: true when only requests from our Front Door are served (the customer filter refuses the rest). */
    public boolean frontDoorOnly() {
        return trust == Trust.FRONT_DOOR;
    }

    /**
     * AZ-1: true when the request's forwarded headers are believed: from a trusted proxy's address (proxy-ips), or
     * carrying our Front Door's id (front-door).
     */
    public boolean isTrustedForwarder(HttpServletRequest request) {
        if (trust == Trust.PROXY_IPS) {
            return isTrustedProxy(request.getRemoteAddr());
        }
        var ids = request.getHeaders(FRONT_DOOR_ID_HEADER);
        var values = ids == null ? List.<String>of() : Collections.list(ids);
        return values.size() == 1 && values.get(0) != null && frontDoorId.equalsIgnoreCase(values.get(0).trim());
    }

    /** AZ-1: the request's client IP under the trust rule; null when none can be worked out. */
    public String resolve(HttpServletRequest request) {
        if (trust == Trust.PROXY_IPS) {
            return resolve(request.getRemoteAddr(), request.getHeader("X-Forwarded-For"));
        }
        if (isTrustedForwarder(request)) {
            var client = normalise(request.getHeader(FRONT_DOOR_CLIENT_IP_HEADER));
            if (client != null) {
                return client;
            }
        }
        return normalise(request.getRemoteAddr());
    }

    /** The client IP, or null when the peer address is missing or malformed. */
    public String resolve(String remoteAddr, String forwardedFor) {
        var peer = normalise(remoteAddr);
        if (peer == null) {
            return null;
        }
        if (forwardedFor == null || forwardedFor.isBlank() || !isTrusted(peer)) {
            return peer;
        }
        var entries = forwardedFor.split(",");
        for (int i = entries.length - 1; i >= 0; i--) {
            var candidate = normalise(entries[i]);
            if (candidate == null) {
                return peer;
            }
            if (!isTrusted(candidate)) {
                return candidate;
            }
        }
        return peer;
    }

    /** True when this peer address is a configured trusted proxy (T1-L0: also for X-Forwarded-Host in the log). */
    public boolean isTrustedProxy(String remoteAddr) {
        var peer = normalise(remoteAddr);
        return peer != null && isTrusted(peer);
    }

    private boolean isTrusted(String ip) {
        return trustedProxies.stream().anyMatch(matcher -> matcher.matches(ip));
    }

    /**
     * An IP literal in canonical text form, or null. Accepts IPv4, IPv6, "[IPv6]:port" and
     * "IPv4:port" (some proxies add the port); anything else, including host names, is rejected.
     */
    static String normalise(String raw) {
        if (raw == null) {
            return null;
        }
        var value = raw.trim();
        if (value.isEmpty() || value.length() > 64) {
            return null;
        }
        if (value.startsWith("[")) {
            var end = value.indexOf(']');
            if (end < 0) {
                return null;
            }
            value = value.substring(1, end);
        } else if (value.indexOf(':') > 0 && value.indexOf(':') == value.lastIndexOf(':')) {
            value = value.substring(0, value.indexOf(':'));
        }
        if (IPV4.matcher(value).matches()) {
            return value;
        }
        if (value.contains(":") && IPV6_CHARS.matcher(value).matches() && value.length() <= MAX_IP_LENGTH) {
            try {
                // A literal containing ':' is parsed, never resolved through DNS.
                var address = java.net.InetAddress.getByName(value);
                return address instanceof java.net.Inet6Address ? value.toLowerCase(Locale.ROOT) : null;
            } catch (java.net.UnknownHostException | SecurityException e) {
                return null;
            }
        }
        return null;
    }

    /** True for an IP literal or "IP/prefix" with a prefix in range. Used to validate trusted-proxies. */
    static boolean isValidProxyEntry(String entry) {
        if (entry == null) {
            return false;
        }
        var parts = entry.trim().split("/", -1);
        if (parts.length > 2) {
            return false;
        }
        var address = parts[0];
        boolean ipv4 = IPV4.matcher(address).matches();
        if (!ipv4 && (normalise(address) == null || !address.contains(":"))) {
            return false;
        }
        if (parts.length == 1) {
            return true;
        }
        try {
            var prefix = Integer.parseInt(parts[1]);
            return prefix >= 0 && prefix <= (ipv4 ? 32 : 128);
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
