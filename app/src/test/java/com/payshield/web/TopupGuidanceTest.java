package com.payshield.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.payment.state.CustomerView;
import java.util.EnumSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class TopupGuidanceTest {
    /** Money may be in flight, or (FAILED) may have left the customer's account without coming back yet. */
    static final EnumSet<CustomerView> UNRESOLVED = EnumSet.of(CustomerView.VERIFYING, CustomerView.PENDING, CustomerView.PAID_CREDIT_PENDING,
                                                              CustomerView.UNDER_REVIEW, CustomerView.REFUND_PENDING, CustomerView.FAILED);

    @ParameterizedTest @EnumSource(CustomerView.class)
    void onlyUnresolvedPaymentsGetGuidanceAndItAlwaysWarnsAboutPinAndOtp(CustomerView view) {
        var steps = TopupGuidance.of(view);
        assertThat(steps.isEmpty()).isEqualTo(!UNRESOLVED.contains(view));
        if (!steps.isEmpty()) assertThat(steps).anyMatch(s -> s.title().contains("UPI PIN or OTP"));
    }

    /** The "don't pay again" step appears exactly where TopupControls holds, so it never repeats a status message that already says it. */
    @ParameterizedTest @EnumSource(CustomerView.class)
    void theDoNotPayAgainStepFollowsTheHoldRule(CustomerView view) {
        assertThat(TopupGuidance.of(view).stream().anyMatch(TopupGuidance.Step::hold)).isEqualTo(TopupControls.of(view).hold());
    }

    /** §10 truthfulness: guidance never claims money moved before the provider says so. */
    @Test void noStepPromisesARefundOrCredit() {
        for (var view : UNRESOLVED)
            for (var s : TopupGuidance.of(view))
                assertThat((s.title() + " " + s.text()).toLowerCase()).doesNotContain("money returned", "refunded to", "has been credited", "guarantee");
    }

    /** A failed payment's possible debit is explained without promising the money is back before the provider confirms it. */
    @Test void aFailedPaymentExplainsADebitWithoutClaimingItWasReturned() {
        var first = TopupGuidance.of(CustomerView.FAILED).getFirst();
        assertThat(first.title()).contains("debit");
        assertThat(first.text()).contains("once the provider confirms").doesNotContain("has been returned", "refunded to");
    }

    /** Expiry closes the top-up, not the question "was I debited?": an expired top-up with a failed attempt keeps the FAILED steps. */
    @Test void anExpiredTopupWithAFailedAttemptKeepsTheDebitGuidance() {
        assertThat(TopupGuidance.of(CustomerView.EXPIRED, true)).isEqualTo(TopupGuidance.of(CustomerView.FAILED));
        assertThat(TopupGuidance.of(CustomerView.EXPIRED, false)).isEmpty();
        assertThat(TopupGuidance.of(CustomerView.PENDING, true)).isEqualTo(TopupGuidance.of(CustomerView.PENDING));
    }

    @Test void aConfirmedButUncreditedPaymentIsReassuredNotAlarmed() {
        assertThat(TopupGuidance.of(CustomerView.PAID_CREDIT_PENDING).getFirst().title()).isEqualTo("Your payment is confirmed");
    }
}
