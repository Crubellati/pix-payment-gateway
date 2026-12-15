package com.crubellati.pixgateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.UUID;

/**
 * Merchant wallet. Concurrency is controlled with JPA optimistic locking (@Version):
 * two concurrent debits/credits read the same version and only one can commit.
 * The database also enforces CHECK (balance_cents >= 0) as a last line of defense.
 */
@Entity
@Table(name = "wallets")
public class Wallet {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "merchant_id", nullable = false, unique = true)
    private UUID merchantId;

    @Column(name = "balance_cents", nullable = false)
    private long balanceCents;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Wallet() {
    }

    private Wallet(UUID id, UUID merchantId, long balanceCents, Instant now) {
        this.id = id;
        this.merchantId = merchantId;
        this.balanceCents = balanceCents;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static Wallet create(UUID merchantId, long initialBalanceCents, Instant now) {
        if (initialBalanceCents < 0) {
            throw new IllegalArgumentException("Initial balance cannot be negative");
        }
        return new Wallet(UUID.randomUUID(), merchantId, initialBalanceCents, now);
    }

    public void credit(long amountCents, Instant now) {
        if (amountCents <= 0) {
            throw new IllegalArgumentException("Credit amount must be positive");
        }
        this.balanceCents += amountCents;
        this.updatedAt = now;
    }

    public void debit(long amountCents, Instant now) {
        if (amountCents <= 0) {
            throw new IllegalArgumentException("Debit amount must be positive");
        }
        if (amountCents > balanceCents) {
            throw new InsufficientFundsException(balanceCents, amountCents);
        }
        this.balanceCents -= amountCents;
        this.updatedAt = now;
    }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public long getBalanceCents() { return balanceCents; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
