package com.crubellati.pixgateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Merchant API key for machine-to-machine authentication (header X-API-Key).
 * Only the SHA-256 hash and a short display prefix are persisted; the raw key is never stored.
 */
@Entity
@Table(name = "api_keys")
public class ApiKey {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Column(name = "key_prefix", nullable = false, updatable = false, length = 24)
    private String keyPrefix;

    @Column(name = "key_hash", nullable = false, updatable = false, unique = true, length = 64)
    private String keyHash;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    protected ApiKey() {
    }

    private ApiKey(UUID id, UUID merchantId, String name, String keyPrefix, String keyHash, Instant createdAt) {
        this.id = id;
        this.merchantId = merchantId;
        this.name = name;
        this.keyPrefix = keyPrefix;
        this.keyHash = keyHash;
        this.active = true;
        this.createdAt = createdAt;
    }

    public static ApiKey create(UUID merchantId, String name, String keyPrefix, String keyHash, Instant now) {
        return new ApiKey(UUID.randomUUID(), merchantId, name, keyPrefix, keyHash, now);
    }

    public void revoke(Instant now) {
        this.active = false;
        this.revokedAt = now;
    }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public String getName() { return name; }
    public String getKeyPrefix() { return keyPrefix; }
    public String getKeyHash() { return keyHash; }
    public boolean isActive() { return active; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getRevokedAt() { return revokedAt; }
}
