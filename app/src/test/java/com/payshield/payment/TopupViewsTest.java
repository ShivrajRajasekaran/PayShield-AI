package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.payment.state.CustomerView;
import com.payshield.payment.state.ProviderStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TopupViewsTest {
    static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z"), EXPIRY = T0.plus(Duration.ofMinutes(15));

    static TopupIntent intent() { return TopupIntent.open(UUID.randomUUID(), UUID.randomUUID(), 50_000, "idem-key-1234", "0".repeat(64), T0, EXPIRY); }

    @Test void openUnpaidIntentIsReadyToPay() {
        var v = TopupViews.of(intent(), null, T0);
        assertThat(v.view()).isEqualTo(CustomerView.AWAITING_PAYMENT);
        assertThat(v.message()).isEqualTo(CustomerView.AWAITING_PAYMENT.message);
        assertThat(v.canPay()).isTrue();
        assertThat(v.amount()).isEqualTo(new BigDecimal("500.00"));
        assertThat(v.amountFormatted()).isEqualTo("₹500.00");
        assertThat(v.attempt()).isNull();
    }

    /** The sweeper may not have run yet: never show "Ready to pay" next to canPay = false. */
    @Test void unpaidIntentPastExpiryShowsExpiredBeforeTheSweeperRuns() {
        var v = TopupViews.of(intent(), null, EXPIRY);
        assertThat(v.status()).isEqualTo("OPEN");
        assertThat(v.view()).isEqualTo(CustomerView.EXPIRED);
        assertThat(v.canPay()).isFalse();
    }

    @Test void failedAttemptLeavesAnOpenIntentPayable() {
        var i = intent();
        var a = PaymentAttempt.start(i, null, "simupi", T0);
        a.rejected(T0);
        var v = TopupViews.of(i, a, T0.plusSeconds(1));
        assertThat(v.view()).isEqualTo(CustomerView.FAILED);
        assertThat(v.canPay()).isTrue();
        assertThat(v.attempt().providerStatus()).isEqualTo(ProviderStatus.FAILED.name());
    }

    @Test void liveAttemptBlocksPaying() {
        var i = intent();
        var a = PaymentAttempt.start(i, null, "simupi", T0);
        i.markPaying(T0);
        var v = TopupViews.of(i, a, T0.plusSeconds(1));
        assertThat(v.view()).isEqualTo(CustomerView.VERIFYING);
        assertThat(v.canPay()).isFalse();
    }
}
