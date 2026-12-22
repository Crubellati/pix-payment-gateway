package com.crubellati.pixgateway.web.dto;

import com.crubellati.pixgateway.domain.ApiKey;
import com.crubellati.pixgateway.security.ApiScopes;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ApiKeyResponse(
        UUID id,
        String name,
        String keyPrefix,
        List<String> scopes,
        boolean active,
        Instant createdAt,
        Instant expiresAt,
        Instant lastUsedAt,
        Instant revokedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) String apiKey
) {
    /**
     * @param plaintextKey full key to disclose once (creation), or null when listing/revoking
     */
    public static ApiKeyResponse from(ApiKey key, String plaintextKey) {
        return new ApiKeyResponse(key.getId(), key.getName(), key.getKeyPrefix(),
                ApiScopes.sortedList(key.getScopes()), key.isActive(), key.getCreatedAt(),
                key.getExpiresAt(), key.getLastUsedAt(), key.getRevokedAt(), plaintextKey);
    }
}
