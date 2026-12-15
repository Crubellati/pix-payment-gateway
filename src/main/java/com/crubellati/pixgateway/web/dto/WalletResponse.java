package com.crubellati.pixgateway.web.dto;

import com.crubellati.pixgateway.domain.Wallet;

import java.time.Instant;
import java.util.UUID;

public record WalletResponse(
        UUID walletId,
        UUID merchantId,
        long balanceCents,
        String currency,
        Instant updatedAt
) {
    public static WalletResponse from(Wallet wallet) {
        return new WalletResponse(wallet.getId(), wallet.getMerchantId(), wallet.getBalanceCents(),
                "BRL", wallet.getUpdatedAt());
    }
}
