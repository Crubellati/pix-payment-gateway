package com.crubellati.pixgateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "webhook_subscriptions")
public class WebhookSubscription {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "url", nullable = false, length = 500)
    private String url;

    @Column(name = "secret", nullable = false, length = 128)
    private String secret;

    /** Comma-separated event types, or "*" for all events. */
    @Column(name = "events", nullable = false, length = 255)
    private String events;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected WebhookSubscription() {
    }

    private WebhookSubscription(UUID id, UUID merchantId, String url, String secret, String events, Instant now) {
        this.id = id;
        this.merchantId = merchantId;
        this.url = url;
        this.secret = secret;
        this.events = events;
        this.active = true;
        this.createdAt = now;
    }

    public static WebhookSubscription create(UUID merchantId, String url, String secret, String events, Instant now) {
        return new WebhookSubscription(UUID.randomUUID(), merchantId, url, secret, events, now);
    }

    public boolean subscribesTo(String eventType) {
        if (events == null || events.isBlank() || events.trim().equals("*")) {
            return true;
        }
        return eventList().stream().anyMatch(e -> e.equals("*") || e.equalsIgnoreCase(eventType));
    }

    public List<String> eventList() {
        if (events == null || events.isBlank()) {
            return List.of("*");
        }
        return Arrays.stream(events.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    public void deactivate() {
        this.active = false;
    }

    /** Stores the (encrypted) secret value; use SecretCipher to encrypt/decrypt. */
    public void rotateSecret(String encryptedSecret) {
        this.secret = encryptedSecret;
    }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public String getUrl() { return url; }
    public String getSecret() { return secret; }
    public String getEvents() { return events; }
    public boolean isActive() { return active; }
    public Instant getCreatedAt() { return createdAt; }
}
