package com.payshield.web;

import static com.payshield.payment.state.CustomerView.*;

import com.payshield.payment.state.CustomerView;
import java.util.EnumSet;
import java.util.Set;

/**
 * Which controls the top-up page shows for a view. Everything not listed as {@link #FINAL} counts as money that may be
 * in flight, so a new {@link CustomerView} lands on the safe side (warn, poll) until it is placed deliberately.
 */
record TopupControls(boolean checkable, boolean hold, Poll poll) {
    /**
     * How often the page re-reads the stored status (it never asks the provider). FAST: a status check, or later a webhook
     * or the reconciliation sweep, may move it soon; SLOW: a person or the provider's refund flow resolves it.
     */
    enum Poll { OFF, FAST, SLOW }

    /** Final, or waiting for the customer to act: nothing to warn about or wait for. */
    private static final Set<CustomerView> FINAL = EnumSet.of(AWAITING_PAYMENT, COMPLETED, FAILED, REVERSED, REFUNDED, EXPIRED);
    /** A provider status check can still move these forward; an escalated (UNDER_REVIEW) attempt is left to the team. */
    private static final Set<CustomerView> CHECKABLE = EnumSet.of(VERIFYING, PENDING, PAID_CREDIT_PENDING);
    /** Their status message already says not to pay again, so the banner would repeat it. */
    private static final Set<CustomerView> MESSAGE_WARNS = EnumSet.of(VERIFYING, UNDER_REVIEW);
    private static final Set<CustomerView> SLOW = EnumSet.of(UNDER_REVIEW, REFUND_PENDING);

    static TopupControls of(CustomerView view) {
        if (FINAL.contains(view)) return new TopupControls(false, false, Poll.OFF);
        return new TopupControls(CHECKABLE.contains(view), !MESSAGE_WARNS.contains(view), SLOW.contains(view) ? Poll.SLOW : Poll.FAST);
    }
}
