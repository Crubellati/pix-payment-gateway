package com.crubellati.pixgateway.web.dto;

import com.crubellati.pixgateway.domain.LedgerEntry;
import com.crubellati.pixgateway.domain.LedgerEntryType;

import java.time.Instant;
import java.util.UUID;

public record LedgerEntryResponse(
        UUID id,
        LedgerEntryType type,
        long amountCents,
        long balanceAfterCents,
        UUID chargeId,
        String description,
        Instant createdAt
) {
    public static LedgerEntryResponse from(LedgerEntry entry) {
        return new LedgerEntryResponse(entry.getId(), entry.getType(), entry.getAmountCents(),
                entry.getBalanceAfterCents(), entry.getChargeId(), entry.getDescription(), entry.getCreatedAt());
    }
}
