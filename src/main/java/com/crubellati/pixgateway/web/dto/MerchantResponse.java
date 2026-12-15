package com.crubellati.pixgateway.web.dto;

import com.crubellati.pixgateway.domain.Merchant;
import com.crubellati.pixgateway.domain.Role;

import java.time.Instant;
import java.util.UUID;

public record MerchantResponse(
        UUID id,
        String name,
        String email,
        Role role,
        String pixKey,
        Instant createdAt
) {
    public static MerchantResponse from(Merchant merchant) {
        return new MerchantResponse(merchant.getId(), merchant.getName(), merchant.getEmail(),
                merchant.getRole(), merchant.getPixKey(), merchant.getCreatedAt());
    }
}
