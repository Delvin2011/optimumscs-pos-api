package com.optimumscs.pos.tenancy;

import java.util.Set;

/**
 * T3-1: names no customer can have: they are, or may become, the platform's own addresses (&lt;name&gt;.pos.…, e.g.
 * admin.pos.optimumscs.co.za, the vendor portal). The platform database refuses them too (CK_tenants_slug_not_reserved,
 * db/platform V5, V6); the local stack's scripts keep the same names in their own list (_common.ps1). T3-2 (V6) adds
 * names the platform may use for itself, and the portal refuses them when an operator creates a customer.
 */
public final class CustomerNames {
    public static final Set<String> RESERVED = Set.of("admin", "api", "www", "portal", "platform", "app", "auth", "login", "sso",
            "status", "mail", "static", "cdn", "assets", "help", "support", "docs", "billing", "internal");

    private CustomerNames() {
    }

    public static boolean isReserved(String slug) {
        return slug != null && RESERVED.contains(slug);
    }
}
