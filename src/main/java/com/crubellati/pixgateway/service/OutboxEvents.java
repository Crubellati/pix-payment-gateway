package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.domain.Charge;
import com.crubellati.pixgateway.domain.OutboxEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public final class OutboxEvents {

    public static final String CHARGE_PAID = "charge.paid";
    public static final String CHARGE_REFUNDED = "charge.refunded";
    public static final String CHARGE_EXPIRED = "charge.expired";

    private OutboxEvents() {
    }

    public static OutboxEvent chargePaid(Charge charge, String pspEventId, ObjectMapper mapper, Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("txid", charge.getTxid());
        data.put("merchantId", charge.getMerchantId().toString());
        data.put("amountCents", charge.getAmountCents());
        data.put("status", charge.getStatus().name());
        data.put("paidAt", charge.getPaidAt().toString());
        data.put("endToEndId", charge.getEndToEndId());
        data.put("pspEventId", pspEventId);
        String payload = envelope(mapper, CHARGE_PAID, now, data);
        return OutboxEvent.create(charge.getMerchantId(), charge.getTxid(), CHARGE_PAID, payload, now);
    }

    public static OutboxEvent chargeRefunded(Charge charge, long refundedAmountCents, ObjectMapper mapper, Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("txid", charge.getTxid());
        data.put("merchantId", charge.getMerchantId().toString());
        data.put("amountCents", charge.getAmountCents());
        data.put("status", charge.getStatus().name());
        data.put("refundedAmountCents", refundedAmountCents);
        data.put("totalRefundedCents", charge.getRefundedAmountCents());
        data.put("remainingAmountCents", charge.remainingRefundableCents());
        data.put("refundedAt", charge.getRefundedAt().toString());
        String payload = envelope(mapper, CHARGE_REFUNDED, now, data);
        return OutboxEvent.create(charge.getMerchantId(), charge.getTxid(), CHARGE_REFUNDED, payload, now);
    }

    public static OutboxEvent chargeExpired(Charge charge, ObjectMapper mapper, Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("txid", charge.getTxid());
        data.put("merchantId", charge.getMerchantId().toString());
        data.put("amountCents", charge.getAmountCents());
        data.put("status", charge.getStatus().name());
        data.put("expiredAt", now.toString());
        String payload = envelope(mapper, CHARGE_EXPIRED, now, data);
        return OutboxEvent.create(charge.getMerchantId(), charge.getTxid(), CHARGE_EXPIRED, payload, now);
    }

    public static String envelope(ObjectMapper mapper, String type, Instant now, Map<String, Object> data) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("id", UUID.randomUUID().toString());
        root.put("type", type);
        root.put("createdAt", now.toString());
        root.put("data", data);
        try {
            return mapper.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialize outbox event", e);
        }
    }
}
