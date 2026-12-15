package com.crubellati.pixgateway.web.dto;

public record LoginResponse(
        String accessToken,
        String tokenType,
        long expiresInSeconds,
        MerchantResponse merchant
) {
}
