package com.crubellati.pixgateway.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WalletTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    @Test
    void creditAndDebitUpdateBalance() {
        Wallet wallet = Wallet.create(UUID.randomUUID(), 1000L, NOW);
        wallet.credit(500L, NOW.plusSeconds(1));
        assertThat(wallet.getBalanceCents()).isEqualTo(1500L);
        wallet.debit(700L, NOW.plusSeconds(2));
        assertThat(wallet.getBalanceCents()).isEqualTo(800L);
        assertThat(wallet.getUpdatedAt()).isEqualTo(NOW.plusSeconds(2));
    }

    @Test
    void debitMoreThanBalanceFails() {
        Wallet wallet = Wallet.create(UUID.randomUUID(), 1000L, NOW);
        assertThatThrownBy(() -> wallet.debit(1001L, NOW))
                .isInstanceOf(InsufficientFundsException.class)
                .satisfies(ex -> {
                    InsufficientFundsException funds = (InsufficientFundsException) ex;
                    assertThat(funds.getAvailableBalanceCents()).isEqualTo(1000L);
                    assertThat(funds.getRequestedAmountCents()).isEqualTo(1001L);
                });
        assertThat(wallet.getBalanceCents()).isEqualTo(1000L);
    }

    @Test
    void rejectsNonPositiveAmountsAndNegativeInitialBalance() {
        Wallet wallet = Wallet.create(UUID.randomUUID(), 100L, NOW);
        assertThatThrownBy(() -> wallet.credit(0L, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wallet.debit(-5L, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Wallet.create(UUID.randomUUID(), -1L, NOW)).isInstanceOf(IllegalArgumentException.class);
    }
}
