package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TopupIntentTest {
    static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z"), EXPIRES = T0.plusSeconds(900);

    static TopupIntent open() {
        return TopupIntent.open(UUID.randomUUID(), UUID.randomUUID(), 50_000, "idem-key-1234", "0".repeat(64), T0, EXPIRES);
    }

    @Test void openIsPayableUntilExpiry() {
        var i = open();
        assertThat(i.getStatus()).isEqualTo(IntentStatus.OPEN);
        assertThat(i.getCurrency()).isEqualTo("INR");
        assertThat(i.isPayable(T0)).isTrue();
        assertThat(i.isPayable(EXPIRES)).isFalse();
    }

    @Test void payingIntentReopensButIsNeverExpiredMidPayment() {
        var i = open();
        i.markPaying(T0);
        assertThat(i.isPayable(T0)).isFalse();
        i.expire(EXPIRES);
        assertThat(i.getStatus()).isEqualTo(IntentStatus.PAYING);
        i.reopen(T0);
        assertThat(i.getStatus()).isEqualTo(IntentStatus.OPEN);
    }

    @Test void closedIntentIsNotReopenedOrExpired() {
        var i = open();
        i.close(T0);
        i.reopen(T0);
        i.expire(EXPIRES);
        assertThat(i.getStatus()).isEqualTo(IntentStatus.CLOSED);
    }
}
