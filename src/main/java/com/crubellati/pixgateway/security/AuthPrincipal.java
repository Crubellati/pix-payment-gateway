package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.domain.Role;

import java.util.Set;
import java.util.UUID;

/**
 * Authenticated caller. {@code apiKeyId} is non-null when authentication came from an X-API-Key
 * header; in that case {@code scopes} restricts what the key may do. JWT sessions and legacy keys
 * behave as full access.
 */
public record AuthPrincipal(UUID merchantId, String email, String name, Role role,
                            Set<String> scopes, UUID apiKeyId) {

    /** Full-access principal (JWT-authenticated merchant). */
    public AuthPrincipal(UUID merchantId, String email, String name, Role role) {
        this(merchantId, email, name, role, null, null);
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }

    public boolean isApiKey() {
        return apiKeyId != null;
    }

    public boolean hasScope(String requiredScope) {
        if (!isApiKey() || scopes == null || scopes.contains(ApiScopes.WILDCARD)) {
            return true;
        }
        return scopes.contains(requiredScope);
    }

    public Set<String> effectiveScopes() {
        return scopes == null ? Set.of(ApiScopes.WILDCARD) : scopes;
    }
}
