package com.crubellati.pixgateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Transactional outbox row: written in the same DB transaction that changes the
 * charge/wallet state, then relayed asynchronously to the message broker.
 */
@Entity
@Table(name = "outbox_events")
public class OutboxEvent {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "aggregate_id", nullable = false, updatable = false, length = 64)
    private String aggregateId;

    @Column(name = "event_type", nullable = false, updatable = false, length = 60)
    private String eventType;

    @Column(name = "payload", nullable = false, updatable = false, length = 8000)
    private String payload;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "processed_at")
    private Instant processedAt;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    protected OutboxEvent() {
    }

    private OutboxEvent(UUID id, UUID merchantId, String aggregateId, String eventType, String payload, Instant createdAt) {
        this.id = id;
        this.merchantId = merchantId;
        this.aggregateId = aggregateId;
        this.eventType = eventType;
        this.payload = payload;
        this.createdAt = createdAt;
        this.attempts = 0;
    }

    public static OutboxEvent create(UUID merchantId, String aggregateId, String eventType, String payload, Instant now) {
        return new OutboxEvent(UUID.randomUUID(), merchantId, aggregateId, eventType, payload, now);
    }

    public void markPublished(Instant now) {
        this.attempts++;
        this.processedAt = now;
    }

    public void registerFailedAttempt() {
        this.attempts++;
    }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public String getAggregateId() { return aggregateId; }
    public String getEventType() { return eventType; }
    public String getPayload() { return payload; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getProcessedAt() { return processedAt; }
    public int getAttempts() { return attempts; }
}
