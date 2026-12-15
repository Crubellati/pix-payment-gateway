package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class PspWebhookServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static final String SECRET = "unit-test-psp-secret";

    private MessageBus messageBus;
    private ObjectMapper mapper;
    private PspWebhookService service;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper().findAndRegisterModules();
        messageBus = mock(MessageBus.class);
        AppProperties properties = new AppProperties();
        properties.getPsp().setWebhookSecret(SECRET);
        properties.getPsp().setTimestampTolerance(Duration.ofMinutes(5));
        service = new PspWebhookService(properties, mapper, messageBus, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private String rawPayload(String eventId, String type, String txid, Long amountCents) throws Exception {
        return mapper.writeValueAsString(new PspWebhookPayload(eventId, type, txid, "E123", amountCents, NOW));
    }

    private String signature(long timestamp, String rawBody) {
        return "sha256=" + HmacUtils.hmacSha256Hex(SECRET, timestamp + "." + rawBody);
    }

    private void assertApiError(Runnable action, HttpStatus status, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class, ex -> {
            assertThat(ex.getStatus()).isEqualTo(status);
            assertThat(ex.getCode()).isEqualTo(code);
        });
    }

    @Test
    void acceptsValidSignedWebhookAndEnqueuesRawPayload() throws Exception {
        String raw = rawPayload("evt-1", "pix.payment.confirmed", "TX1", 1000L);
        long timestamp = NOW.getEpochSecond();

        String eventId = service.receive(raw, signature(timestamp, raw), String.valueOf(timestamp));

        assertThat(eventId).isEqualTo("evt-1");
        verify(messageBus).publish(QueueNames.PSP_WEBHOOKS, raw);
    }

    @Test
    void rejectsMissingHeadersWithUnauthorized() throws Exception {
        String raw = rawPayload("evt-1", "pix.payment.confirmed", "TX1", 1000L);

        assertApiError(() -> service.receive(raw, null, null), HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE");
        verifyNoInteractions(messageBus);
    }

    @Test
    void rejectsWrongSignature() throws Exception {
        String raw = rawPayload("evt-1", "pix.payment.confirmed", "TX1", 1000L);
        long timestamp = NOW.getEpochSecond();

        assertApiError(() -> service.receive(raw, signature(timestamp, raw + "tampered"), String.valueOf(timestamp)),
                HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE");
        verifyNoInteractions(messageBus);
    }

    @Test
    void rejectsNonNumericTimestampHeader() throws Exception {
        String raw = rawPayload("evt-1", "pix.payment.confirmed", "TX1", 1000L);

        assertApiError(() -> service.receive(raw, "sha256=deadbeef", "not-a-number"),
                HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE");
        verifyNoInteractions(messageBus);
    }

    @Test
    void rejectsStaleTimestamp() throws Exception {
        String raw = rawPayload("evt-1", "pix.payment.confirmed", "TX1", 1000L);
        long staleTimestamp = NOW.minus(Duration.ofMinutes(5)).minusSeconds(1).getEpochSecond();

        assertApiError(() -> service.receive(raw, signature(staleTimestamp, raw), String.valueOf(staleTimestamp)),
                HttpStatus.UNAUTHORIZED, "STALE_WEBHOOK");
        verifyNoInteractions(messageBus);
    }

    @Test
    void rejectsFutureTimestampOutsideTolerance() throws Exception {
        String raw = rawPayload("evt-1", "pix.payment.confirmed", "TX1", 1000L);
        long futureTimestamp = NOW.plus(Duration.ofMinutes(5)).plusSeconds(1).getEpochSecond();

        assertApiError(() -> service.receive(raw, signature(futureTimestamp, raw), String.valueOf(futureTimestamp)),
                HttpStatus.UNAUTHORIZED, "STALE_WEBHOOK");
        verifyNoInteractions(messageBus);
    }

    @Test
    void rejectsCraftedTimestampThatUsedToOverflowFreshnessCheck() throws Exception {
        // now - (Long.MIN_VALUE + now) overflows to Long.MIN_VALUE; Math.abs(Long.MIN_VALUE) is still negative,
        // so a naive "Math.abs(now - timestamp) > tolerance" check was bypassed. Signature is valid (signed with the shared secret).
        long craftedTimestamp = Long.MIN_VALUE + NOW.getEpochSecond();
        String raw = rawPayload("evt-overflow", "pix.payment.confirmed", "TX1", 1000L);

        assertApiError(() -> service.receive(raw, signature(craftedTimestamp, raw), String.valueOf(craftedTimestamp)),
                HttpStatus.UNAUTHORIZED, "STALE_WEBHOOK");
        verifyNoInteractions(messageBus);
    }

    @Test
    void rejectsMalformedJsonEvenWithValidSignature() {
        String raw = "{not-json";
        long timestamp = NOW.getEpochSecond();

        assertApiError(() -> service.receive(raw, signature(timestamp, raw), String.valueOf(timestamp)),
                HttpStatus.BAD_REQUEST, "INVALID_PSP_WEBHOOK");
        verifyNoInteractions(messageBus);
    }

    @Test
    void rejectsPayloadMissingRequiredFields() throws Exception {
        String raw = "{\"type\":\"pix.payment.confirmed\",\"amountCents\":100}";
        long timestamp = NOW.getEpochSecond();

        assertApiError(() -> service.receive(raw, signature(timestamp, raw), String.valueOf(timestamp)),
                HttpStatus.BAD_REQUEST, "INVALID_PSP_WEBHOOK");
        verifyNoInteractions(messageBus);
    }

    @Test
    void rejectsBlankBody() {
        assertApiError(() -> service.receive("   ", "sha256=abc", "123"), HttpStatus.BAD_REQUEST, "INVALID_PSP_WEBHOOK");
        verifyNoInteractions(messageBus);
    }
}
