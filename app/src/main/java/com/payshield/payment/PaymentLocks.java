package com.payshield.payment;

import com.payshield.common.error.PayShieldException;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Enforces the global lock order topup_intents → payment_attempts. The pay transaction binds its payment_requests row in
 * between (V3); callers lock reconciliation_cases and then wallets afterwards, in that order, and never hold these locks
 * across a provider HTTP call. The webhook inbox (provider_events) takes no lock that outlives one autocommit statement.
 */
@Component
public class PaymentLocks {
    public record LockedAttempt(TopupIntent intent, PaymentAttempt attempt) {}
    private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts;
    PaymentLocks(TopupIntentRepository intents, PaymentAttemptRepository attempts) { this.intents = intents; this.attempts = attempts; }

    /**
     * Must be the FIRST load of this intent/attempt in the transaction: if either entity is already managed, Hibernate
     * returns that (possibly stale) instance instead of the row state read under the lock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAttempt lockAttempt(UUID attemptId) {
        UUID intentId = attempts.findIntentIdById(attemptId).orElseThrow(PayShieldException::notFound);
        var intent = intents.findByIdForUpdate(intentId).orElseThrow(PayShieldException::notFound);
        var attempt = attempts.findByIdForUpdate(attemptId).orElseThrow(PayShieldException::notFound);
        return new LockedAttempt(intent, attempt);
    }
}
