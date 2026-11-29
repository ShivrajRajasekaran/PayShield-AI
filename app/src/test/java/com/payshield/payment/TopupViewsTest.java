package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.payment.state.CustomerView;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.payment.state.RecoveryStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TopupViewsTest {
    static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z"), EXPIRY = T0.plus(Duration.ofMinutes(15));

    static PaymentAttempt failed(TopupIntent i, RecoveryStatus recovery) {
        var a = PaymentAttempt.start(i, null, "simupi", T0);
        a.rejected(T0);
        a.setRecovery(recovery, T0);
        return a;
    }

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

    /** Reachable: a late SUCCEEDED for a FAILED attempt is a CONFLICT that escalates after the intent was reopened. */
    @Test void escalatedFailedAttemptIsUnderReviewAndBlocksPaying() {
        var i = intent();
        var v = TopupViews.of(i, failed(i, RecoveryStatus.ESCALATED), T0.plusSeconds(1));
        assertThat(v.view()).isEqualTo(CustomerView.UNDER_REVIEW);
        assertThat(v.canPay()).isFalse();
    }

    @Test void refundPendingFailedAttemptBlocksPaying() {
        var i = intent();
        var v = TopupViews.of(i, failed(i, RecoveryStatus.REFUND_PENDING), T0.plusSeconds(1));
        assertThat(v.view()).isEqualTo(CustomerView.REFUND_PENDING);
        assertThat(v.canPay()).isFalse();
    }

    /** Expiry must not hide money that is still being returned. */
    @Test void expiryDoesNotMaskARefundInProgress() {
        var i = intent();
        var a = failed(i, RecoveryStatus.REFUND_PENDING);
        i.expire(EXPIRY);
        var v = TopupViews.of(i, a, EXPIRY);
        assertThat(v.view()).isEqualTo(CustomerView.REFUND_PENDING);
        assertThat(v.canPay()).isFalse();
    }

    @Test void expiredIntentWithACleanlyFailedAttemptShowsExpired() {
        var i = intent();
        var a = failed(i, RecoveryStatus.NONE);
        i.expire(EXPIRY);
        var v = TopupViews.of(i, a, EXPIRY);
        assertThat(v.view()).isEqualTo(CustomerView.EXPIRED);
        assertThat(v.canPay()).isFalse();
        // truthfulness: a payment WAS attempted, so "expired before payment" would be false
        assertThat(v.message()).contains("failed payment").doesNotContain("before payment");
    }

    @Test void openIntentWithACleanlyFailedAttemptShowsFailedAndMayRetry() {
        var i = intent();
        var v = TopupViews.of(i, failed(i, RecoveryStatus.NONE), T0.plusSeconds(1));
        assertThat(v.view()).isEqualTo(CustomerView.FAILED);
        assertThat(v.canPay()).isTrue();
    }

    /** Defensive: an intent that is neither payable nor explained by an attempt must never read "Ready to pay" with canPay=false. */
    @Test void payingIntentWithoutAttemptIsNotShownAsReadyToPay() {
        var i = intent();
        i.markPaying(T0);
        var v = TopupViews.of(i, null, T0.plusSeconds(1));
        assertThat(v.view()).isEqualTo(CustomerView.UNDER_REVIEW);
        assertThat(v.canPay()).isFalse();
    }

    @Test void closedIntentWithoutAttemptPastExpiryShowsExpired() {
        var i = intent();
        i.close(T0);
        var v = TopupViews.of(i, null, EXPIRY);
        assertThat(v.view()).isEqualTo(CustomerView.EXPIRED);
        assertThat(v.canPay()).isFalse();
    }

    /** Hand-off from 1.8: an indeterminate initiation later verified FAILED is cleanly failed once recovery is NONE. */
    @Test void indeterminateThenVerifiedFailedFreesTheIntent() {
        var i = intent();
        var a = PaymentAttempt.start(i, null, "simupi", T0);
        i.markPaying(T0);
        a.indeterminate(T0, T0.plusSeconds(5));
        a.applyProviderStatus(ProviderStatus.FAILED, T0.plusSeconds(6));
        assertThat(TopupViews.of(i, a, T0.plusSeconds(6)).canPay()).as("still RECONCILIATION_PENDING").isFalse();
        a.setRecovery(RecoveryStatus.NONE, T0.plusSeconds(6));
        i.reopen(T0.plusSeconds(6));
        var v = TopupViews.of(i, a, T0.plusSeconds(6));
        assertThat(v.view()).isEqualTo(CustomerView.FAILED);
        assertThat(v.canPay()).isTrue();
    }
}
