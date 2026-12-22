package com.crubellati.pixgateway.security;

import com.crubellati.pixgateway.common.ApiException;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Least-privilege scopes for machine-to-machine API keys.
 *
 * <p>Stored as a comma-separated string on {@code api_keys.scopes}. {@code *} (or a legacy key with
 * no scopes recorded) grants full access. JWT-authenticated merchants are never restricted by scopes.</p>
 */
public final class ApiScopes {

    public static final String WILDCARD = "*";
    public static final String CHARGES_READ = "charges:read";
    public static final String CHARGES_WRITE = "charges:write";
    public static final String WALLET_READ = "wallet:read";
    public static final String WALLET_WRITE = "wallet:write";
    public static final String WEBHOOKS_READ = "webhooks:read";
    public static final String WEBHOOKS_WRITE = "webhooks:write";
    public static final String EVENTS_READ = "events:read";
    public static final String API_KEYS_MANAGE = "api-keys:manage";

    /** Every scope a caller may request explicitly (the wildcard is accepted too). */
    public static final Set<String> ALL = Set.of(
            CHARGES_READ, CHARGES_WRITE,
            WALLET_READ, WALLET_WRITE,
            WEBHOOKS_READ, WEBHOOKS_WRITE,
            EVENTS_READ, API_KEYS_MANAGE);

    private ApiScopes() {
    }

    /**
     * Validates and normalizes the requested scopes into the persisted comma-separated form.
     * Null/empty means full access ({@code *}); unknown scopes are rejected with {@code 400}.
     */
    public static String normalize(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return WILDCARD;
        }
        Set<String> normalized = new TreeSet<>();
        for (String raw : requested) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String scope = raw.trim().toLowerCase(Locale.ROOT);
            if (WILDCARD.equals(scope)) {
                return WILDCARD;
            }
            if (!ALL.contains(scope)) {
                throw ApiException.badRequest("UNKNOWN_API_SCOPE",
                        "Unknown scope '" + raw + "'. Supported scopes: " + String.join(", ", new TreeSet<>(ALL)) + ", " + WILDCARD);
            }
            normalized.add(scope);
        }
        return normalized.isEmpty() ? WILDCARD : String.join(",", normalized);
    }

    /** Parses the persisted form; null/blank means full access for backward compatibility. */
    public static Set<String> parse(String stored) {
        if (stored == null || stored.isBlank()) {
            return Set.of(WILDCARD);
        }
        Set<String> parsed = new LinkedHashSet<>();
        for (String part : stored.split(",")) {
            String scope = part.trim().toLowerCase(Locale.ROOT);
            if (!scope.isEmpty()) {
                parsed.add(scope);
            }
        }
        return parsed.isEmpty() ? Set.of(WILDCARD) : Set.copyOf(parsed);
    }

    /** Sorted view for API responses. */
    public static List<String> sortedList(String stored) {
        return new ArrayList<>(new TreeSet<>(parse(stored)));
    }
}
