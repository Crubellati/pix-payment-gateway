package com.crubellati.pixgateway.web.dto;

import com.crubellati.pixgateway.domain.ApiKey;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.UUID;

public record ApiKeyResponse(
        UUID id,
        String name,
        String keyPrefix,
        boolean active,
        Instant createdAt,
        Instant revokedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) String apiKey
) {
    /**
     * @param plaintextKey full key to disclose once (creation), or null when listing/revoking
     */
    public static ApiKeyResponse from(ApiKey key, String plaintextKey) {
        return new ApiKeyResponse(key.getId(), key.getName(), key.getKeyPrefix(), key.isActive(),
                key.getCreatedAt(), key.getRevokedAt(), plaintextKey);
    }
}
