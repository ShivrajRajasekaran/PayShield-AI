package com.payshield.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WalletTest {
    private final Wallet wallet = new Wallet(UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH);

    @Test void creditAndDebitMoveTheBalance() {
        assertThat(wallet.credit(50_000)).isEqualTo(50_000);
        assertThat(wallet.debit(20_000)).isEqualTo(30_000);
        assertThat(wallet.debit(30_000)).isZero();
    }

    @Test void debitBeyondBalanceIsRefusedAndLeavesBalanceUnchanged() {
        wallet.credit(100);
        assertThatThrownBy(() -> wallet.debit(101)).isInstanceOf(Wallet.InsufficientBalanceException.class);
        assertThat(wallet.getBalancePaise()).isEqualTo(100);
    }

    @ParameterizedTest @ValueSource(longs = {0, -1, -500, Long.MIN_VALUE})
    void nonPositiveAmountsAreRejected(long amount) {
        wallet.credit(1_000);
        assertThatThrownBy(() -> wallet.credit(amount)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wallet.debit(amount)).isInstanceOf(IllegalArgumentException.class);
        assertThat(wallet.getBalancePaise()).isEqualTo(1_000);
    }

    @Test void creditOverflowThrowsInsteadOfWrapping() {
        wallet.credit(Long.MAX_VALUE - 1);
        assertThatThrownBy(() -> wallet.credit(2)).isInstanceOf(ArithmeticException.class);
        assertThat(wallet.getBalancePaise()).isEqualTo(Long.MAX_VALUE - 1);
    }
}
