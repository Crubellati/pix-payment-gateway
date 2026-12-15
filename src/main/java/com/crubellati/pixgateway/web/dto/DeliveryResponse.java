package com.crubellati.pixgateway.web.dto;

import com.crubellati.pixgateway.domain.DeliveryStatus;
import com.crubellati.pixgateway.domain.WebhookDelivery;

import java.time.Instant;
import java.util.UUID;

public record DeliveryResponse(
        UUID id,
        UUID subscriptionId,
        UUID eventId,
        String eventType,
        DeliveryStatus status,
        int attempts,
        int maxAttempts,
        Instant nextAttemptAt,
        Integer lastStatusCode,
        String lastError,
        Instant createdAt,
        Instant updatedAt,
        Instant deliveredAt
) {
    public static DeliveryResponse from(WebhookDelivery delivery) {
        return new DeliveryResponse(
                delivery.getId(),
                delivery.getSubscriptionId(),
                delivery.getEventId(),
                delivery.getEventType(),
                delivery.getStatus(),
                delivery.getAttempts(),
                delivery.getMaxAttempts(),
                delivery.getNextAttemptAt(),
                delivery.getLastStatusCode(),
                delivery.getLastError(),
                delivery.getCreatedAt(),
                delivery.getUpdatedAt(),
                delivery.getDeliveredAt());
    }
}
