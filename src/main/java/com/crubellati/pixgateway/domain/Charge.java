package com.crubellati.pixgateway.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.UUID;

/**
 * Pix charge with an explicit state machine:
 * PENDING -> PAID -> REFUNDED
 * PENDING -> EXPIRED
 */
@Entity
@Table(name = "charges")
public class Charge {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "txid", nullable = false, unique = true, length = 35)
    private String txid;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private UUID merchantId;

    @Column(name = "amount_cents", nullable = false, updatable = false)
    private long amountCents;

    @Column(name = "description", length = 255)
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ChargeStatus status;

    @Column(name = "pix_payload", nullable = false, length = 1024)
    private String pixPayload;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "paid_at")
    private Instant paidAt;

    @Column(name = "refunded_at")
    private Instant refundedAt;

    @Column(name = "end_to_end_id", length = 64)
    private String endToEndId;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    protected Charge() {
    }

    private Charge(UUID id, String txid, UUID merchantId, long amountCents, String description,
                   String pixPayload, Instant expiresAt, Instant createdAt) {
        this.id = id;
        this.txid = txid;
        this.merchantId = merchantId;
        this.amountCents = amountCents;
        this.description = description;
        this.status = ChargeStatus.PENDING;
        this.pixPayload = pixPayload;
        this.expiresAt = expiresAt;
        this.createdAt = createdAt;
    }

    public static Charge create(UUID merchantId, String txid, long amountCents, String description,
                                String pixPayload, Instant expiresAt, Instant now) {
        return new Charge(UUID.randomUUID(), txid, merchantId, amountCents, description, pixPayload, expiresAt, now);
    }

    public void markPaid(String endToEndId, Instant paidAt) {
        if (status != ChargeStatus.PENDING) {
            throw new IllegalStateException("Cannot mark charge as PAID from status " + status);
        }
        this.status = ChargeStatus.PAID;
        this.endToEndId = endToEndId;
        this.paidAt = paidAt;
    }

    public void markRefunded(Instant refundedAt) {
        if (status != ChargeStatus.PAID) {
            throw new IllegalStateException("Cannot refund charge with status " + status);
        }
        this.status = ChargeStatus.REFUNDED;
        this.refundedAt = refundedAt;
    }

    public void markExpired() {
        if (status == ChargeStatus.PENDING) {
            this.status = ChargeStatus.EXPIRED;
        }
    }

    public UUID getId() { return id; }
    public String getTxid() { return txid; }
    public UUID getMerchantId() { return merchantId; }
    public long getAmountCents() { return amountCents; }
    public String getDescription() { return description; }
    public ChargeStatus getStatus() { return status; }
    public String getPixPayload() { return pixPayload; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getPaidAt() { return paidAt; }
    public Instant getRefundedAt() { return refundedAt; }
    public String getEndToEndId() { return endToEndId; }
    public long getVersion() { return version; }
}
