package com.crubellati.pixgateway.web.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * @param scopes        optional least-privilege scopes (e.g. ["charges:read","wallet:read"]); empty = full access (*)
 * @param expiresInDays optional lifetime in days; null = never expires
 */
public record CreateApiKeyRequest(
        @NotBlank @Size(max = 100) String name,
        List<@Size(max = 64) String> scopes,
        @Min(1) @Max(3650) Integer expiresInDays
) {
    /** Full-access, non-expiring key. */
    public CreateApiKeyRequest(String name) {
        this(name, null, null);
    }
}
