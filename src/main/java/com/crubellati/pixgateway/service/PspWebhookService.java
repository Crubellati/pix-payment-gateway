package com.crubellati.pixgateway.service;

import com.crubellati.pixgateway.common.ApiException;
import com.crubellati.pixgateway.common.HmacUtils;
import com.crubellati.pixgateway.config.AppProperties;
import com.crubellati.pixgateway.messaging.MessageBus;
import com.crubellati.pixgateway.messaging.QueueNames;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;

/**
 * PSP webhook ingress: verifies HMAC signature + timestamp tolerance, validates the payload
 * and enqueues it for asynchronous processing (returns immediately to the PSP).
 */
@Service
public class PspWebhookService {

    private static final Logger log = LoggerFactory.getLogger(PspWebhookService.class);

    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final MessageBus messageBus;
    private final Clock clock;

    public PspWebhookService(AppProperties properties, ObjectMapper objectMapper, MessageBus messageBus, Clock clock) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.messageBus = messageBus;
        this.clock = clock;
    }

    public String receive(String rawBody, String signatureHeader, String timestampHeader) {
        if (rawBody == null || rawBody.isBlank()) {
            throw ApiException.badRequest("INVALID_PSP_WEBHOOK", "Request body is required");
        }
        if (signatureHeader == null || signatureHeader.isBlank() || timestampHeader == null || timestampHeader.isBlank()) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Missing X-PSP-Signature or X-PSP-Timestamp header");
        }
        String timestampValue = timestampHeader.trim();
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampValue);
        } catch (NumberFormatException e) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Invalid X-PSP-Timestamp header");
        }
        long toleranceSeconds = Math.max(0, properties.getPsp().getTimestampTolerance().toSeconds());
        long nowEpochSeconds = clock.instant().getEpochSecond();
        // Range comparison avoids overflow in (now - timestamp) / Math.abs for extreme timestamp values
        if (timestamp < nowEpochSeconds - toleranceSeconds || timestamp > nowEpochSeconds + toleranceSeconds) {
            throw ApiException.unauthorized("STALE_WEBHOOK", "Webhook timestamp is outside the allowed tolerance");
        }
        String signedPayload = timestampValue + "." + rawBody;
        if (!HmacUtils.verifySha256Header(properties.getPsp().getWebhookSecret(), signedPayload, signatureHeader)) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Webhook signature verification failed");
        }

        PspWebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawBody, PspWebhookPayload.class);
        } catch (JsonProcessingException e) {
            throw ApiException.badRequest("INVALID_PSP_WEBHOOK", "Malformed webhook payload");
        }
        if (isBlank(payload.eventId()) || isBlank(payload.type()) || isBlank(payload.txid())) {
            throw ApiException.badRequest("INVALID_PSP_WEBHOOK", "eventId, type and txid are required");
        }

        messageBus.publish(QueueNames.PSP_WEBHOOKS, rawBody);
        log.info("PSP webhook {} ({}) accepted for txid {}", payload.eventId(), payload.type(), payload.txid());
        return payload.eventId();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
