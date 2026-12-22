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
 *
 * <p>{@code scopes} is a comma-separated list of {@code ApiScopes} values (or {@code *} for full access);
 * null on legacy rows is treated as full access. {@code expiresAt} is optional (null = never expires).</p>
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

    @Column(name = "scopes", length = 500)
    private String scopes;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "last_used_at")
    private Instant lastUsedAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    protected ApiKey() {
    }

    private ApiKey(UUID id, UUID merchantId, String name, String keyPrefix, String keyHash,
                   String scopes, Instant expiresAt, Instant createdAt) {
        this.id = id;
        this.merchantId = merchantId;
        this.name = name;
        this.keyPrefix = keyPrefix;
        this.keyHash = keyHash;
        this.scopes = scopes;
        this.expiresAt = expiresAt;
        this.active = true;
        this.createdAt = createdAt;
    }

    /** Full-access, non-expiring key (backward-compatible factory). */
    public static ApiKey create(UUID merchantId, String name, String keyPrefix, String keyHash, Instant now) {
        return create(merchantId, name, keyPrefix, keyHash, null, null, now);
    }

    public static ApiKey create(UUID merchantId, String name, String keyPrefix, String keyHash,
                                String scopes, Instant expiresAt, Instant now) {
        return new ApiKey(UUID.randomUUID(), merchantId, name, keyPrefix, keyHash, scopes, expiresAt, now);
    }

    public void revoke(Instant now) {
        this.active = false;
        this.revokedAt = now;
    }

    public void markUsed(Instant now) {
        this.lastUsedAt = now;
    }

    public boolean isExpired(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public String getName() { return name; }
    public String getKeyPrefix() { return keyPrefix; }
    public String getKeyHash() { return keyHash; }
    public String getScopes() { return scopes; }
    public boolean isActive() { return active; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getLastUsedAt() { return lastUsedAt; }
    public Instant getRevokedAt() { return revokedAt; }
}
