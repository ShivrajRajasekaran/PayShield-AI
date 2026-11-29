package com.payshield.payment;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.payment.provider.PaymentProviders;
import com.payshield.payment.provider.ProviderPaymentRequest;
import com.payshield.risk.Gate;
import com.payshield.risk.RiskService;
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
    /** STARTED: this request created the attempt; JOINED: it joined the live attempt; REPLAYED: its key was already used for it. */
    public enum PayOutcome { STARTED, JOINED, REPLAYED }
    private record Prepared(PaymentAttempt attempt, PayOutcome outcome) {}

    private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts; private final PaymentRequests requests;
    private final PaymentProviders providers; private final PaymentStateService state; private final PaymentSettlement settlement;
    private final PaymentProperties props; private final TransactionTemplate tx; private final AuditLog audit; private final Clock clock;
    private final RiskService risk;

    PaymentOrchestrator(TopupIntentRepository intents, PaymentAttemptRepository attempts, PaymentRequests requests, PaymentProviders providers,
                        PaymentStateService state, PaymentSettlement settlement, PaymentProperties props, TransactionTemplate tx,
                        AuditLog audit, Clock clock, RiskService risk) {
        this.intents = intents; this.attempts = attempts; this.requests = requests; this.providers = providers; this.state = state;
        this.settlement = settlement; this.props = props; this.tx = tx; this.audit = audit; this.clock = clock; this.risk = risk;
    }

    /**
     * Never call inside a transaction: performs HTTP. Idempotent per (customer, idempotencyKey): a replay returns
     * REPLAYED without touching the gate or the provider, even if the attempt has since failed and freed the intent.
     *
     * @param acknowledgeRisk the customer's acknowledgement of a HIGH/UNKNOWN risk warning (D3 graduated consent)
     * @throws PayShieldException NOT_FOUND for an unknown or foreign intent; IDEMPOTENCY_KEY_REUSED for the key with a
     *                            different request; INTENT_NOT_PAYABLE when it is expired/closed; RISK_ASSESSMENT_REQUIRED /
     *                            _EXPIRED, ACKNOWLEDGEMENT_REQUIRED, HARD_OUTAGE from the risk gate
     */
    public PayOutcome pay(UUID customerId, UUID intentId, String idempotencyKey, boolean acknowledgeRisk) {
        var prepared = tx.execute(s -> prepare(customerId, intentId, idempotencyKey, acknowledgeRisk));
        if (prepared.outcome() != PayOutcome.STARTED) return prepared.outcome();   // the existing attempt stands as it is
        var a = prepared.attempt();
        var result = providers.of(a.getProvider()).initiate(new ProviderPaymentRequest(a.getId().toString(), a.getAmountPaise(), a.getCurrency()), a.getIdempotencyKey());
        if (state.recordInitiation(a.getId(), result)) settlement.creditSafely(a.getId());
        return PayOutcome.STARTED;
    }

    /** Lock order: intent (ownership: a stranger gets 404 before any key logic) → payment_requests → attempt. */
    private Prepared prepare(UUID customerId, UUID intentId, String idempotencyKey, boolean acknowledgeRisk) {
        var intent = intents.findByIdAndCustomerIdForUpdate(intentId, customerId).orElseThrow(PayShieldException::notFound);
        var now = clock.instant();
        switch (requests.bind(customerId, idempotencyKey, IdempotencyKeys.sha256("pay-v1|" + intentId + "|" + acknowledgeRisk), intentId, now)) {
            case REPLAY -> { return new Prepared(null, PayOutcome.REPLAYED); }
            case CONFLICT -> throw new PayShieldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "This Idempotency-Key was already used with a different request.");
            case NEW -> { }
        }
        var live = attempts.findLiveByIntentId(intentId);
        if (live.isPresent()) return new Prepared(live.get(), PayOutcome.JOINED);
        if (!intent.isPayable(now)) throw new PayShieldException(ErrorCode.INTENT_NOT_PAYABLE, "This top-up can no longer be paid.");
        UUID assessmentId = riskGate(customerId, intentId, acknowledgeRisk, now);
        var start = PaymentAttempt.start(intent, assessmentId, providers.forNewPayments().name(), now);
        // Lease for the first send (a re-send waits for it) and due-sweep safety net if we die before recording the answer.
        start.scheduleCheck(now.plus(props.notFoundGrace()));
        var attempt = attempts.saveAndFlush(start);
        intent.markPaying(now);
        audit.record("payment_attempt", attempt.getId(), Actor.customer(customerId), "ATTEMPT_CREATED", Map.of("intentId", intentId.toString()));
        return new Prepared(attempt, PayOutcome.STARTED);
    }

    /**
     * D3 gate, evaluated under the intent lock and AFTER the live-attempt short-circuit (a repeat click joins the in-flight
     * attempt and is never re-gated). Hard availability is revalidated now, not trusted from the assessment.
     */
    private UUID riskGate(UUID customerId, UUID intentId, boolean acknowledgeRisk, java.time.Instant now) {
        var assessment = risk.latest(intentId)
            .orElseThrow(() -> new PayShieldException(ErrorCode.RISK_ASSESSMENT_REQUIRED, "Check payment health before paying."));
        if (assessment.expiredAt(now))
            throw new PayShieldException(ErrorCode.RISK_ASSESSMENT_EXPIRED, "The payment health check expired. Rechecking now.");
        if (assessment.gate() == Gate.BLOCKED || risk.hardOutageNow())
            throw new PayShieldException(ErrorCode.HARD_OUTAGE, "Payments are temporarily unavailable. Nothing has been charged; please recheck shortly.");
        if (assessment.gate() == Gate.ACKNOWLEDGE_TO_CONTINUE) {
            if (!acknowledgeRisk) throw new PayShieldException(ErrorCode.ACKNOWLEDGEMENT_REQUIRED, "Confirm you understand the payment may be delayed.");
            if (risk.acknowledge(assessment.id()))
                audit.record("topup_intent", intentId, Actor.customer(customerId), "RISK_ACKNOWLEDGED",
                             Map.of("assessmentId", assessment.id().toString(), "level", assessment.level().name()));
        }
        return assessment.id();
    }
}
