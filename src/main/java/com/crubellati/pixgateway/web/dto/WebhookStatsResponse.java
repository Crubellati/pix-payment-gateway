package com.crubellati.pixgateway.web.dto;

/**
 * Aggregated webhook delivery counters for a merchant (or global when requested by an admin).
 * successRate = delivered / total (0.0 when there are no deliveries yet).
 */
public record WebhookStatsResponse(
        long total,
        long delivered,
        long failed,
        long pending,
        long deadLetter,
        double successRate
) {
}
