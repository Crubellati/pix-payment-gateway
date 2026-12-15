package com.crubellati.pixgateway.web.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;

/**
 * Optional body for POST /api/v1/charges/{txid}/refund.
 * When amountCents is omitted (or the body is empty), the full remaining amount is refunded.
 */
public record RefundRequest(
        @Positive @Max(100_000_000L) Long amountCents
) {
}
