package com.crubellati.pixgateway.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChargeTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    private Charge newCharge() {
        return Charge.create(UUID.randomUUID(), "TX123", 5000L, "Test", "000201...", NOW.plusSeconds(3600), NOW);
    }

    @Test
    void followsPendingPaidRefundedStateMachine() {
        Charge charge = newCharge();
        assertThat(charge.getStatus()).isEqualTo(ChargeStatus.PENDING);

        charge.markPaid("E123", NOW.plusSeconds(10));
        assertThat(charge.getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(charge.getPaidAt()).isEqualTo(NOW.plusSeconds(10));
        assertThat(charge.getEndToEndId()).isEqualTo("E123");

        charge.markRefunded(NOW.plusSeconds(20));
        assertThat(charge.getStatus()).isEqualTo(ChargeStatus.REFUNDED);
        assertThat(charge.getRefundedAt()).isEqualTo(NOW.plusSeconds(20));
    }

    @Test
    void cannotPayTwiceOrRefundPendingCharge() {
        Charge charge = newCharge();
        charge.markPaid("E123", NOW);
        assertThatThrownBy(() -> charge.markPaid("E456", NOW)).isInstanceOf(IllegalStateException.class);

        Charge pending = newCharge();
        assertThatThrownBy(() -> pending.markRefunded(NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void expiryOnlyAffectsPendingCharges() {
        Charge pending = newCharge();
        pending.markExpired();
        assertThat(pending.getStatus()).isEqualTo(ChargeStatus.EXPIRED);

        Charge paid = newCharge();
        paid.markPaid("E123", NOW);
        paid.markExpired();
        assertThat(paid.getStatus()).isEqualTo(ChargeStatus.PAID);
    }
}
