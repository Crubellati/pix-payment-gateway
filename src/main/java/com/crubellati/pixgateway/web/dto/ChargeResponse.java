package com.crubellati.pixgateway.web.dto;

import com.crubellati.pixgateway.domain.Charge;
import com.crubellati.pixgateway.domain.ChargeStatus;

import java.time.Instant;
import java.util.UUID;

public record ChargeResponse(
        UUID id,
        String txid,
        UUID merchantId,
        long amountCents,
        String description,
        ChargeStatus status,
        String pixCopiaECola,
        Instant expiresAt,
        Instant createdAt,
        Instant paidAt,
        Instant refundedAt,
        long refundedAmountCents,
        String endToEndId
) {
    public static ChargeResponse from(Charge charge) {
        return new ChargeResponse(
                charge.getId(),
                charge.getTxid(),
                charge.getMerchantId(),
                charge.getAmountCents(),
                charge.getDescription(),
                charge.getStatus(),
                charge.getPixPayload(),
                charge.getExpiresAt(),
                charge.getCreatedAt(),
                charge.getPaidAt(),
                charge.getRefundedAt(),
                charge.getRefundedAmountCents(),
                charge.getEndToEndId());
    }
}
