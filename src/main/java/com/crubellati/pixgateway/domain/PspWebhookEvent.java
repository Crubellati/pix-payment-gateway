package com.crubellati.pixgateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Processed PSP webhook events (primary key = provider event id).
 * Inserted in the same transaction that settles the charge, giving database-level
 * idempotency against duplicated or concurrent PSP callbacks.
 */
@Entity
@Table(name = "psp_webhook_events")
public class PspWebhookEvent {

    @Id
    @Column(name = "event_id", nullable = false, updatable = false, length = 80)
    private String eventId;

    @Column(name = "event_type", nullable = false, length = 60)
    private String eventType;

    @Column(name = "txid", nullable = false, length = 35)
    private String txid;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt;

    protected PspWebhookEvent() {
    }

    private PspWebhookEvent(String eventId, String eventType, String txid, Instant processedAt) {
        this.eventId = eventId;
        this.eventType = eventType;
        this.txid = txid;
        this.processedAt = processedAt;
    }

    public static PspWebhookEvent create(String eventId, String eventType, String txid, Instant now) {
        return new PspWebhookEvent(eventId, eventType, txid, now);
    }

    public String getEventId() { return eventId; }
    public String getEventType() { return eventType; }
    public String getTxid() { return txid; }
    public Instant getProcessedAt() { return processedAt; }
}
