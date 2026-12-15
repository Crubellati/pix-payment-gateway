package com.crubellati.pixgateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Immutable append-only ledger record: every balance movement has a matching entry.
 */
@Entity
@Table(name = "ledger_entries")
public class LedgerEntry {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "wallet_id", nullable = false, updatable = false)
    private UUID walletId;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "charge_id", updatable = false)
    private UUID chargeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, updatable = false, length = 30)
    private LedgerEntryType type;

    @Column(name = "amount_cents", nullable = false, updatable = false)
    private long amountCents;

    @Column(name = "balance_after_cents", nullable = false, updatable = false)
    private long balanceAfterCents;

    @Column(name = "description", updatable = false, length = 255)
    private String description;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected LedgerEntry() {
    }

    private LedgerEntry(UUID id, UUID walletId, UUID merchantId, UUID chargeId, LedgerEntryType type,
                        long amountCents, long balanceAfterCents, String description, Instant createdAt) {
        this.id = id;
        this.walletId = walletId;
        this.merchantId = merchantId;
        this.chargeId = chargeId;
        this.type = type;
        this.amountCents = amountCents;
        this.balanceAfterCents = balanceAfterCents;
        this.description = description;
        this.createdAt = createdAt;
    }

    public static LedgerEntry of(Wallet wallet, UUID merchantId, UUID chargeId, LedgerEntryType type,
                                 long amountCents, long balanceAfterCents, String description, Instant now) {
        return new LedgerEntry(UUID.randomUUID(), wallet.getId(), merchantId, chargeId, type,
                amountCents, balanceAfterCents, description, now);
    }

    public UUID getId() { return id; }
    public UUID getWalletId() { return walletId; }
    public UUID getMerchantId() { return merchantId; }
    public UUID getChargeId() { return chargeId; }
    public LedgerEntryType getType() { return type; }
    public long getAmountCents() { return amountCents; }
    public long getBalanceAfterCents() { return balanceAfterCents; }
    public String getDescription() { return description; }
    public Instant getCreatedAt() { return createdAt; }
}
