package com.crubellati.pixgateway.service;

import java.time.Instant;

public record PspWebhookPayload(
        String eventId,
        String type,
        String txid,
        String endToEndId,
        Long amountCents,
        Instant paidAt
) {
}
