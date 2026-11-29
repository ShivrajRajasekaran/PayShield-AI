package com.payshield.payment.provider.razorpay;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.payment.provider.RecoveryEvidence;
import com.payshield.payment.provider.razorpay.RazorpayStatusMapping.Mapped;
import com.payshield.payment.provider.razorpay.RazorpayStatusMapping.Order;
import com.payshield.payment.provider.razorpay.RazorpayStatusMapping.Payment;
import com.payshield.payment.state.ProviderStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class RazorpayStatusMappingTest {
    static final Instant CREATED = Instant.parse("2026-11-29T10:00:00Z");
    static final Duration ABANDON = Duration.ofMinutes(20);
    static final Order ORDER = new Order("order_A", 50_000, "INR", CREATED);

    static Mapped map(Instant now, Payment... payments) { return RazorpayStatusMapping.map(ORDER, List.of(payments), now, ABANDON); }
    static Payment p(String status) { return new Payment(status, 50_000, "INR", null); }

    @Test void capturedIsSuccessWithThePaymentsAmount() {
        assertThat(map(CREATED, new Payment("captured", 50_000, "INR", null)))
            .isEqualTo(new Mapped(ProviderStatus.SUCCEEDED, RecoveryEvidence.NONE, 50_000, "INR"));
    }

    @Test void oneCapturedPaymentWinsOverEarlierFailedAttempts() {
        assertThat(map(CREATED, p("failed"), p("failed"), p("captured")).status()).isEqualTo(ProviderStatus.SUCCEEDED);
    }

    @Test void authorizedButNotCapturedIsStillPendingEvenPastTheAbandonWindow() {
        // Razorpay auto-refunds an uncaptured authorization; it is not our money yet, and not a failure either
        assertThat(map(CREATED.plus(Duration.ofHours(2)), p("authorized")).status()).isEqualTo(ProviderStatus.PENDING);
    }

    @Test void unpaidOrderStaysPendingWhileTheCustomerMayStillBeInCheckout() {
        assertThat(map(CREATED.plus(ABANDON).minusSeconds(1)).status()).isEqualTo(ProviderStatus.PENDING);
        assertThat(map(CREATED.plus(ABANDON).minusSeconds(1), p("failed")).status()).isEqualTo(ProviderStatus.PENDING);  // they can retry in Checkout
    }

    @Test void unpaidOrderFailsOnceAbandoned() {
        assertThat(map(CREATED.plus(ABANDON))).isEqualTo(new Mapped(ProviderStatus.FAILED, RecoveryEvidence.NONE, 50_000, "INR"));
        assertThat(map(CREATED.plus(ABANDON), p("failed"), p("created")).status()).isEqualTo(ProviderStatus.FAILED);
    }

    @Test void refundsAreRecoveryEvidenceOnAVerifiedSuccess() {
        assertThat(map(CREATED, p("refunded"))).extracting(Mapped::status, Mapped::recovery)
            .containsExactly(ProviderStatus.SUCCEEDED, RecoveryEvidence.REFUNDED);
        assertThat(map(CREATED, new Payment("captured", 50_000, "INR", "full")).recovery()).isEqualTo(RecoveryEvidence.REFUNDED);
        assertThat(map(CREATED, new Payment("captured", 50_000, "INR", "partial")).recovery()).isEqualTo(RecoveryEvidence.REFUND_PENDING);
    }

    @Test void aCapturedAmountThatDiffersFromTheOrderIsReportedAsCapturedSoSettlementCanRefuseIt() {
        assertThat(map(CREATED, new Payment("captured", 49_999, "INR", null)).amountPaise()).isEqualTo(49_999);
    }
}
