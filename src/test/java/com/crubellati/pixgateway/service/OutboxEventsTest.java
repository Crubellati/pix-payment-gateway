package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.domain.Charge;
import com.crubellati.pixgateway.domain.ChargeStatus;
import com.crubellati.pixgateway.domain.OutboxEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxEventsTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();

    private Charge paidCharge(long amountCents) {
        Charge charge = Charge.create(UUID.randomUUID(), "TXOUTBOX1", amountCents, "Test",
                "000201...", NOW.plusSeconds(3600), NOW);
        charge.markPaid("E2E123", NOW.plusSeconds(1));
        return charge;
    }

    @Test
    void chargePaidEnvelopeCarriesPaymentData() throws Exception {
        Charge charge = paidCharge(12345L);

        OutboxEvent event = OutboxEvents.chargePaid(charge, "psp-event-1", mapper, NOW.plusSeconds(2));

        assertThat(event.getEventType()).isEqualTo("charge.paid");
        assertThat(event.getAggregateId()).isEqualTo("TXOUTBOX1");
        assertThat(event.getMerchantId()).isEqualTo(charge.getMerchantId());
        JsonNode root = mapper.readTree(event.getPayload());
        assertThat(root.get("id").asText()).isNotBlank();
        assertThat(root.get("type").asText()).isEqualTo("charge.paid");
        assertThat(root.get("createdAt").asText()).isEqualTo(NOW.plusSeconds(2).toString());
        JsonNode data = root.get("data");
        assertThat(data.get("txid").asText()).isEqualTo("TXOUTBOX1");
        assertThat(data.get("amountCents").asLong()).isEqualTo(12345L);
        assertThat(data.get("status").asText()).isEqualTo("PAID");
        assertThat(data.get("endToEndId").asText()).isEqualTo("E2E123");
        assertThat(data.get("pspEventId").asText()).isEqualTo("psp-event-1");
        assertThat(data.get("paidAt").asText()).isEqualTo(charge.getPaidAt().toString());
    }

    @Test
    void chargeExpiredEnvelopeCarriesExpirationData() throws Exception {
        Charge charge = Charge.create(UUID.randomUUID(), "TXEXPIRED1", 7000L, "Expired charge",
                "000201...", NOW.minusSeconds(1), NOW.minusSeconds(3600));
        charge.markExpired();

        OutboxEvent event = OutboxEvents.chargeExpired(charge, mapper, NOW);

        assertThat(event.getEventType()).isEqualTo("charge.expired");
        assertThat(event.getAggregateId()).isEqualTo("TXEXPIRED1");
        JsonNode root = mapper.readTree(event.getPayload());
        assertThat(root.get("type").asText()).isEqualTo("charge.expired");
        assertThat(root.get("createdAt").asText()).isEqualTo(NOW.toString());
        JsonNode data = root.get("data");
        assertThat(data.get("txid").asText()).isEqualTo("TXEXPIRED1");
        assertThat(data.get("merchantId").asText()).isEqualTo(charge.getMerchantId().toString());
        assertThat(data.get("amountCents").asLong()).isEqualTo(7000L);
        assertThat(data.get("status").asText()).isEqualTo("EXPIRED");
        assertThat(data.get("expiredAt").asText()).isEqualTo(NOW.toString());
    }

    @Test
    void chargeRefundedEnvelopeCarriesPartialRefundBreakdown() throws Exception {
        Charge charge = paidCharge(10000L);
        charge.refund(3000L, NOW.plusSeconds(5));

        OutboxEvent partial = OutboxEvents.chargeRefunded(charge, 3000L, mapper, NOW.plusSeconds(6));
        assertThat(partial.getEventType()).isEqualTo("charge.refunded");
        JsonNode partialData = mapper.readTree(partial.getPayload()).get("data");
        assertThat(partialData.get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(partialData.get("amountCents").asLong()).isEqualTo(10000L);
        assertThat(partialData.get("refundedAmountCents").asLong()).isEqualTo(3000L);
        assertThat(partialData.get("totalRefundedCents").asLong()).isEqualTo(3000L);
        assertThat(partialData.get("remainingAmountCents").asLong()).isEqualTo(7000L);
        assertThat(partialData.get("refundedAt").asText()).isEqualTo(NOW.plusSeconds(5).toString());

        charge.refund(7000L, NOW.plusSeconds(10));
        assertThat(charge.getStatus()).isEqualTo(ChargeStatus.REFUNDED);
        OutboxEvent full = OutboxEvents.chargeRefunded(charge, 7000L, mapper, NOW.plusSeconds(11));
        JsonNode fullData = mapper.readTree(full.getPayload()).get("data");
        assertThat(fullData.get("status").asText()).isEqualTo("REFUNDED");
        assertThat(fullData.get("refundedAmountCents").asLong()).isEqualTo(7000L);
        assertThat(fullData.get("totalRefundedCents").asLong()).isEqualTo(10000L);
        assertThat(fullData.get("remainingAmountCents").asLong()).isZero();
    }
}
