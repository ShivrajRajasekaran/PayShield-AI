package com.payshield.web;

import com.payshield.payment.state.CustomerView;
import java.util.ArrayList;
import java.util.List;

/**
 * Screen 3's "What to do now": safe next steps while money may be in flight. Copy rule (§10): never say money moved or
 * will move until the provider has confirmed it; the strongest promise is "this page updates when it does".
 * {@code hold} marks the "don't pay again" step, shown exactly where {@link TopupControls#hold()} is (a status message that
 * already says it is not repeated).
 */
final class TopupGuidance {
    private TopupGuidance() {}
    record Step(String icon, String title, String text, boolean hold) {}

    private static final Step DONT_PAY_AGAIN = new Step("bi-slash-circle", "Don’t pay again for this top-up",
        "A second payment could charge you twice. This page updates on its own when the payment is resolved.", true);
    private static final Step BANK_DEBIT = new Step("bi-bank", "Seeing a debit in your bank app?",
        "It belongs to this top-up. If the provider confirms it, it is added to your wallet; if not, the provider’s reversal "
        + "process applies. Paying again will not speed either up.", false);
    private static final Step SUPPORT_REF = new Step("bi-headset", "Contacting support?",
        "Quote the support reference above. It links your bank statement to this payment, with no need to share account details.", false);
    private static final Step NEVER_SHARE = new Step("bi-shield-lock", "Never share your UPI PIN or OTP",
        "PayShield and its support team will never ask for them.", false);

    /** Expiry closes the top-up, not the question "was I debited?": an expired top-up whose last attempt failed keeps the FAILED steps. */
    static List<Step> of(CustomerView view, boolean attempted) {
        return of(view == CustomerView.EXPIRED && attempted ? CustomerView.FAILED : view);
    }

    static List<Step> of(CustomerView view) {
        var steps = new ArrayList<Step>();
        switch (view) {
            case VERIFYING -> steps.add(new Step("bi-hourglass-split", "We’re confirming this payment with the provider",
                "This can take a few minutes. You can close this page; we keep checking automatically.", false));
            case PAID_CREDIT_PENDING -> steps.add(new Step("bi-patch-check", "Your payment is confirmed",
                "We’re adding it to your wallet automatically. There’s nothing you need to do.", false));
            case REFUND_PENDING -> steps.add(new Step("bi-hourglass", "A refund is being processed by the provider",
                "We’ll show it as refunded only once the provider confirms it.", false));
            case FAILED -> steps.add(new Step("bi-bank", "Seeing a debit for this payment?",
                "A failed payment should not stay debited: your bank’s reversal process applies, and this page shows the reversal once "
                + "the provider confirms it. If it doesn’t appear, contact support with the reference above.", false));
            case PENDING, UNDER_REVIEW -> { }
            default -> { return List.of(); }
        }
        if (TopupControls.of(view).hold()) steps.add(DONT_PAY_AGAIN);
        if (view == CustomerView.VERIFYING || view == CustomerView.PENDING) steps.add(BANK_DEBIT);
        steps.add(SUPPORT_REF);
        steps.add(NEVER_SHARE);
        return List.copyOf(steps);
    }
}
