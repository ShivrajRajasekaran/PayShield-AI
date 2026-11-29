package com.payshield.wallet;

import com.payshield.payment.PaymentAttempt;

/** Test-only fault injection seam (D4 magic amount ₹x.12). Without a bean, {@link #NONE} is used. */
public interface CreditFaultHook {
    void beforeCredit(PaymentAttempt attempt);
    CreditFaultHook NONE = a -> {};
}
