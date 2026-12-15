package com.crubellati.pixgateway.web.dto;

import com.crubellati.pixgateway.domain.WebhookSubscription;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record SubscriptionResponse(
        UUID id,
        String url,
        List<String> events,
        boolean active,
        @JsonInclude(JsonInclude.Include.NON_NULL) String secret,
        Instant createdAt
) {
    /**
     * @param plaintextSecretForThisResponse plaintext secret to disclose once (creation / rotation), or null to hide it
     */
    public static SubscriptionResponse from(WebhookSubscription subscription, String plaintextSecretForThisResponse) {
        return new SubscriptionResponse(
                subscription.getId(),
                subscription.getUrl(),
                subscription.eventList(),
                subscription.isActive(),
                plaintextSecretForThisResponse,
                subscription.getCreatedAt());
    }
}
