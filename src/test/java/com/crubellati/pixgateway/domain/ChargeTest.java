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
        assertThat(charge.getRefundedAmountCents()).isEqualTo(5000L);
        assertThat(charge.remainingRefundableCents()).isZero();
    }

    @Test
    void cannotPayTwiceOrRefundPendingCharge() {
        Charge charge = newCharge();
        charge.markPaid("E123", NOW);
        assertThatThrownBy(() -> charge.markPaid("E456", NOW)).isInstanceOf(IllegalStateException.class);

        Charge pending = newCharge();
        assertThatThrownBy(() -> pending.markRefunded(NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> pending.refund(100L, NOW)).isInstanceOf(IllegalStateException.class);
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

    @Test
    void supportsCumulativePartialRefundsUntilFullyRefunded() {
        Charge charge = Charge.create(UUID.randomUUID(), "TX123", 10000L, "Test", "000201...", NOW.plusSeconds(3600), NOW);
        charge.markPaid("E123", NOW);
        assertThat(charge.remainingRefundableCents()).isEqualTo(10000L);

        charge.refund(3000L, NOW.plusSeconds(5));
        assertThat(charge.getStatus()).isEqualTo(ChargeStatus.PARTIALLY_REFUNDED);
        assertThat(charge.getRefundedAmountCents()).isEqualTo(3000L);
        assertThat(charge.remainingRefundableCents()).isEqualTo(7000L);
        assertThat(charge.getRefundedAt()).isEqualTo(NOW.plusSeconds(5));

        charge.refund(2000L, NOW.plusSeconds(8));
        assertThat(charge.getStatus()).isEqualTo(ChargeStatus.PARTIALLY_REFUNDED);
        assertThat(charge.getRefundedAmountCents()).isEqualTo(5000L);
        assertThat(charge.remainingRefundableCents()).isEqualTo(5000L);

        charge.refund(5000L, NOW.plusSeconds(12));
        assertThat(charge.getStatus()).isEqualTo(ChargeStatus.REFUNDED);
        assertThat(charge.getRefundedAmountCents()).isEqualTo(10000L);
        assertThat(charge.remainingRefundableCents()).isZero();
        assertThat(charge.getRefundedAt()).isEqualTo(NOW.plusSeconds(12));
    }

    @Test
    void rejectsNonPositiveOrExcessiveRefundAmountsWithoutMutatingState() {
        Charge paid = newCharge();
        paid.markPaid("E123", NOW);

        assertThatThrownBy(() -> paid.refund(0L, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> paid.refund(-10L, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> paid.refund(5001L, NOW))
                .isInstanceOf(RefundExceedsRemainingException.class)
                .satisfies(error -> {
                    RefundExceedsRemainingException ex = (RefundExceedsRemainingException) error;
                    assertThat(ex.getRemainingRefundableCents()).isEqualTo(5000L);
                    assertThat(ex.getRequestedAmountCents()).isEqualTo(5001L);
                });
        assertThat(paid.getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(paid.getRefundedAmountCents()).isZero();

        paid.refund(2000L, NOW);
        assertThatThrownBy(() -> paid.refund(3001L, NOW)).isInstanceOf(RefundExceedsRemainingException.class);
        assertThat(paid.getStatus()).isEqualTo(ChargeStatus.PARTIALLY_REFUNDED);
        assertThat(paid.getRefundedAmountCents()).isEqualTo(2000L);

        // A full refund of the remaining amount still works after a partial refund
        paid.markRefunded(NOW.plusSeconds(1));
        assertThat(paid.getStatus()).isEqualTo(ChargeStatus.REFUNDED);
        assertThat(paid.getRefundedAmountCents()).isEqualTo(5000L);
    }
}
