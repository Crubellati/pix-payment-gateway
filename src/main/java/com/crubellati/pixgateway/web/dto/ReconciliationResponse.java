package com.crubellati.pixgateway.web.dto;

import java.util.UUID;

/**
 * Accounting tie-out: compares the wallet balance column with the signed sum of all ledger entries.
 */
public record ReconciliationResponse(
        UUID walletId,
        UUID merchantId,
        long walletBalanceCents,
        long ledgerBalanceCents,
        boolean consistent,
        int ledgerEntries
) {
}
