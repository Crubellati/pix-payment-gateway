package com.crubellati.pixgateway.web.dto;

import java.time.Instant;
import java.util.UUID;

public record PayoutResponse(
        UUID payoutId,
        long amountCents,
        long balanceAfterCents,
        Instant createdAt
) {
}
