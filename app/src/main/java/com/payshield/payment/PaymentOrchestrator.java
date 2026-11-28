package com.payshield.payment;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.payment.provider.PaymentProvider;
import com.payshield.payment.provider.ProviderPaymentRequest;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pay = short locked transaction (claim the intent, create the attempt) → provider call with NO transaction or lock held →
 * short transaction recording the answer → (if verified) the credit in its own transaction. The intent row lock plus
 * uq_payment_attempts_one_live_per_intent make concurrent clicks converge on ONE attempt and ONE provider call.
 */
@Service
public class PaymentOrchestrator {
    private record Prepared(PaymentAttempt attempt, boolean initiate) {}

    private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts; private final PaymentProvider provider;
    private final PaymentStateService state; private final PaymentSettlement settlement; private final PaymentProperties props;
    private final TransactionTemplate tx; private final AuditLog audit; private final Clock clock;

    PaymentOrchestrator(TopupIntentRepository intents, PaymentAttemptRepository attempts, PaymentProvider provider, PaymentStateService state,
                        PaymentSettlement settlement, PaymentProperties props, TransactionTemplate tx, AuditLog audit, Clock clock) {
        this.intents = intents; this.attempts = attempts; this.provider = provider; this.state = state; this.settlement = settlement;
        this.props = props; this.tx = tx; this.audit = audit; this.clock = clock;
    }

    /**
     * Never call inside a transaction: performs HTTP.
     *
     * @param acknowledgeRisk the customer's acknowledgement of a risk warning; read by the risk gate (Task 2.9), unused in Week 1
     * @throws PayShieldException NOT_FOUND for an unknown or foreign intent; INTENT_NOT_PAYABLE when it is expired/closed
     */
    public void pay(UUID customerId, UUID intentId, boolean acknowledgeRisk) {
        var prepared = tx.execute(s -> prepare(customerId, intentId));
        if (!prepared.initiate()) return;                       // concurrent/repeat click: the live attempt stands as it is
        var a = prepared.attempt();
        var result = provider.initiate(new ProviderPaymentRequest(a.getId().toString(), a.getAmountPaise(), a.getCurrency()), a.getIdempotencyKey());
        if (state.recordInitiation(a.getId(), result)) settlement.creditSafely(a.getId());
    }

    private Prepared prepare(UUID customerId, UUID intentId) {
        var intent = intents.findByIdAndCustomerIdForUpdate(intentId, customerId).orElseThrow(PayShieldException::notFound);
        var live = attempts.findLiveByIntentId(intentId);
        if (live.isPresent()) return new Prepared(live.get(), false);
        var now = clock.instant();
        if (!intent.isPayable(now)) throw new PayShieldException(ErrorCode.INTENT_NOT_PAYABLE, "This top-up can no longer be paid.");
        UUID assessmentId = null;                               // Week 1 has no risk gate; Task 2.9 supplies the assessment
        var start = PaymentAttempt.start(intent, assessmentId, provider.name(), now);
        // Lease for the first send (a re-send waits for it) and due-sweep safety net if we die before recording the answer.
        start.scheduleCheck(now.plus(props.notFoundGrace()));
        var attempt = attempts.saveAndFlush(start);
        intent.markPaying(now);
        audit.record("payment_attempt", attempt.getId(), Actor.customer(customerId), "ATTEMPT_CREATED", Map.of("intentId", intentId.toString()));
        return new Prepared(attempt, true);
    }
}
