package com.crubellati.pixgateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Entity
@Table(name = "webhook_deliveries",
        uniqueConstraints = @UniqueConstraint(name = "uk_delivery_event_subscription", columnNames = {"event_id", "subscription_id"}))
public class WebhookDelivery {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "subscription_id", nullable = false, updatable = false)
    private UUID subscriptionId;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "event_id", nullable = false, updatable = false)
    private UUID eventId;

    @Column(name = "event_type", nullable = false, updatable = false, length = 60)
    private String eventType;

    @Column(name = "payload", nullable = false, updatable = false, length = 8000)
    private String payload;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private DeliveryStatus status;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "max_attempts", nullable = false, updatable = false)
    private int maxAttempts;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_status_code")
    private Integer lastStatusCode;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "delivered_at")
    private Instant deliveredAt;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    protected WebhookDelivery() {
    }

    private WebhookDelivery(UUID id, UUID subscriptionId, UUID merchantId, UUID eventId, String eventType,
                            String payload, int maxAttempts, Instant now) {
        // Truncate to microseconds: TIMESTAMP columns round nanoseconds, which could make nextAttemptAt
        // appear slightly in the future for a worker running in the same microsecond.
        Instant ts = now.truncatedTo(ChronoUnit.MICROS);
        this.id = id;
        this.subscriptionId = subscriptionId;
        this.merchantId = merchantId;
        this.eventId = eventId;
        this.eventType = eventType;
        this.payload = payload;
        this.status = DeliveryStatus.PENDING;
        this.attempts = 0;
        this.maxAttempts = maxAttempts;
        this.nextAttemptAt = ts;
        this.createdAt = ts;
        this.updatedAt = ts;
    }

    public static WebhookDelivery create(UUID subscriptionId, UUID merchantId, UUID eventId, String eventType,
                                         String payload, int maxAttempts, Instant now) {
        return new WebhookDelivery(UUID.randomUUID(), subscriptionId, merchantId, eventId, eventType,
                payload, maxAttempts, now);
    }

    /** Called only by the delivery service inside a transaction that claims this delivery. */
    public void claim(Instant now, Instant visibilityTimeoutUntil) {
        Instant ts = now.truncatedTo(ChronoUnit.MICROS);
        this.attempts++;
        this.nextAttemptAt = visibilityTimeoutUntil.truncatedTo(ChronoUnit.MICROS);
        this.updatedAt = ts;
    }

    public void markDelivered(int statusCode, Instant now) {
        Instant ts = now.truncatedTo(ChronoUnit.MICROS);
        this.status = DeliveryStatus.DELIVERED;
        this.lastStatusCode = statusCode;
        this.lastError = null;
        this.deliveredAt = ts;
        this.updatedAt = ts;
    }

    public void markFailed(int statusCode, String error, Instant nextAttemptAt, Instant now) {
        Instant ts = now.truncatedTo(ChronoUnit.MICROS);
        this.status = DeliveryStatus.FAILED;
        this.lastStatusCode = statusCode > 0 ? statusCode : null;
        this.lastError = truncate(error);
        this.nextAttemptAt = nextAttemptAt.truncatedTo(ChronoUnit.MICROS);
        this.updatedAt = ts;
    }

    public void markDeadLetter(int statusCode, String error, Instant now) {
        Instant ts = now.truncatedTo(ChronoUnit.MICROS);
        this.status = DeliveryStatus.DEAD_LETTER;
        this.lastStatusCode = statusCode > 0 ? statusCode : null;
        this.lastError = truncate(error);
        this.updatedAt = ts;
    }

    public void resetForReplay(Instant now) {
        Instant ts = now.truncatedTo(ChronoUnit.MICROS);
        this.status = DeliveryStatus.PENDING;
        this.attempts = 0;
        this.nextAttemptAt = ts;
        this.lastError = null;
        this.lastStatusCode = null;
        this.updatedAt = ts;
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 500 ? value : value.substring(0, 500);
    }

    public UUID getId() { return id; }
    public UUID getSubscriptionId() { return subscriptionId; }
    public UUID getMerchantId() { return merchantId; }
    public UUID getEventId() { return eventId; }
    public String getEventType() { return eventType; }
    public String getPayload() { return payload; }
    public DeliveryStatus getStatus() { return status; }
    public int getAttempts() { return attempts; }
    public int getMaxAttempts() { return maxAttempts; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public Integer getLastStatusCode() { return lastStatusCode; }
    public String getLastError() { return lastError; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getDeliveredAt() { return deliveredAt; }
    public long getVersion() { return version; }
}
