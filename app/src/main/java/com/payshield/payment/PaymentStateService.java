package com.payshield.payment;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.payment.PaymentLocks.LockedAttempt;
import com.payshield.payment.provider.InitiationResult;
import com.payshield.payment.provider.ProviderPaymentSnapshot;
import com.payshield.payment.provider.RecoveryEvidence;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.payment.state.RecoveryStatus;
import com.payshield.payment.state.RecoveryStatusTransitions;
import com.payshield.payment.state.TransitionResult;
import com.payshield.payment.state.WalletStatus;
import com.payshield.wallet.WalletReversalService;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The ONLY writer of provider/recovery state on attempts. Every method is one short transaction that locks intent → attempt
 * first and performs no network I/O. Audit details carry codes and ids only.
 */
@Service
public class PaymentStateService {
    /**
     * {@code creditDue}: verified, credit-eligible and NOT escalated — the caller credits in a SEPARATE transaction.
     * Escalation is a hard stop for automatic money movement (every Week-1 escalation is contradicted provider evidence).
     */
    public record ApplyResult(TransitionResult transition, boolean quarantined, boolean creditDue) {}

    private final PaymentLocks locks; private final PaymentProperties props; private final AuditLog audit; private final Clock clock;
    private final WalletReversalService reversals;

    PaymentStateService(PaymentLocks locks, PaymentProperties props, AuditLog audit, Clock clock, WalletReversalService reversals) {
        this.locks = locks; this.props = props; this.audit = audit; this.clock = clock; this.reversals = reversals;
    }

    /**
     * Records the provider's answer to an initiation. Rejected frees the intent only when it actually made the attempt FAILED;
     * an answer naming a different provider reference is a conflict (already escalated) and its status is NOT applied.
     * An acceptance for an attempt already verified FAILED means the provider may hold money for a payment we freed:
     * it escalates and blocks the intent instead of being applied.
     *
     * @return true when the answer itself verified success and the wallet credit is due
     */
    @Transactional
    public boolean recordInitiation(UUID attemptId, InitiationResult result) {
        var locked = locks.lockAttempt(attemptId); var a = locked.attempt(); var now = clock.instant();
        var provider = Actor.provider(a.getProvider());
        switch (result) {
            case InitiationResult.Accepted acc -> {
                if (a.getProviderStatus() == ProviderStatus.FAILED) {
                    if (a.getProviderReference() == null) a.bindProviderReference(acc.providerReference());
                    escalate(a, now);
                    if (locked.intent().getStatus() == IntentStatus.OPEN) locked.intent().markPaying(now);   // no new attempt meanwhile
                    audit.record("payment_attempt", attemptId, provider, "INITIATION_ACCEPTED_AFTER_FAILED", Map.of("reportedStatus", acc.status().name()));
                    return false;
                }
                if (a.accepted(acc.providerReference(), now, now.plus(props.confirmationDeadline())) == TransitionResult.CONFLICT) {
                    keepDue(a, now);
                    audit.record("payment_attempt", attemptId, provider, "PROVIDER_REFERENCE_CONFLICT", Map.of("source", "INITIATION"));
                    return false;
                }
                // "accepted, status unrecognised" still proves the provider holds the payment
                var status = acc.status() == ProviderStatus.UNKNOWN ? ProviderStatus.INITIATED : acc.status();
                audit.record("payment_attempt", attemptId, provider, "INITIATION_ACCEPTED", Map.of("providerStatus", status.name()));
                applyStatus(locked, status, "INITIATION", now);
            }
            case InitiationResult.Rejected rej -> {
                var t = a.rejected(now);
                if (t == TransitionResult.APPLIED) freeIntent(locked, now);
                else if (t == TransitionResult.CONFLICT) keepDue(a, now);
                audit.record("payment_attempt", attemptId, provider, t == TransitionResult.CONFLICT ? "INITIATION_REJECTED_CONFLICT" : "INITIATION_REJECTED",
                             Map.of("reason", rej.reason(), "transition", t.name()));
            }
            case InitiationResult.Indeterminate ind -> {
                a.indeterminate(now, later(a.getNextCheckAt(), now.plus(props.unknownRecheck())));   // never cut a re-send lease short
                audit.record("payment_attempt", attemptId, Actor.SYSTEM, "INITIATION_INDETERMINATE", Map.of("reason", ind.reason()));
            }
        }
        return creditDue(a);
    }

    /** Applies VERIFIED provider evidence (authenticated lookup, later signed webhook). A snapshot for another payment is quarantined. */
    @Transactional
    public ApplyResult applySnapshot(UUID attemptId, ProviderPaymentSnapshot snap, String source) {
        var locked = locks.lockAttempt(attemptId); var a = locked.attempt(); var now = clock.instant();
        var mismatch = mismatch(a, snap);
        if (mismatch != null) {
            escalate(a, now);
            audit.record("payment_attempt", attemptId, Actor.provider(a.getProvider()), "PROVIDER_DATA_MISMATCH", Map.of("field", mismatch, "source", source));
            return new ApplyResult(TransitionResult.NO_OP, true, false);
        }
        if (a.getProviderReference() == null) a.bindProviderReference(snap.providerReference());
        // Recovery BEFORE status: a refund/reversal under way must keep a FAILED attempt's intent blocked (freeIntent).
        boolean recovery = snap.recovery() != RecoveryEvidence.NONE;
        if (recovery) applyRecovery(a, snap.recovery(), source, now);
        var t = applyStatus(locked, snap.status(), source, now);
        // after the status: a terminal status clears next_check_at, but a refund still pending must stay due
        if (recovery) scheduleRecoveryCheck(a, now);
        // evidence that money is going back never leads to a credit, even alongside SUCCEEDED
        return new ApplyResult(t, false, !recovery && t != TransitionResult.CONFLICT && creditDue(a));
    }

    /**
     * Task 3.4: verified provider evidence that money went back. REVERSED/REFUNDED on a credited wallet posts ONE
     * compensating REVERSAL entry in this transaction (lock order intent → attempt → wallet); if the money was already
     * spent, it escalates instead (never a negative balance). REFUND_PENDING records the state only and keeps the attempt
     * due, so reconciliation looks again until the provider confirms the refund. An ESCALATED attempt moves no money
     * automatically, in either direction. Duplicates are silent; a stale step backwards (REFUNDED then REFUND_PENDING) is
     * ignored and audited.
     */
    private void applyRecovery(PaymentAttempt a, RecoveryEvidence evidence, String source, Instant now) {
        var target = switch (evidence) {
            case REVERSED -> RecoveryStatus.REVERSED;
            case REFUND_PENDING -> RecoveryStatus.REFUND_PENDING;
            case REFUNDED -> RecoveryStatus.REFUNDED;
            case NONE -> throw new IllegalArgumentException("no recovery evidence");
        };
        var current = a.getRecoveryStatus();
        var provider = Actor.provider(a.getProvider());
        if (current == target) return;
        if (current == RecoveryStatus.ESCALATED) {
            audit.record("payment_attempt", a.getId(), provider, "RECOVERY_EVIDENCE_WHILE_ESCALATED", Map.of("recovery", target.name(), "source", source));
            return;
        }
        if (!RecoveryStatusTransitions.allowed(current, target)) {
            audit.record("payment_attempt", a.getId(), provider, "STALE_RECOVERY_IGNORED",
                         Map.of("current", current.name(), "reported", target.name(), "source", source));
            return;
        }
        boolean returnsMoney = target != RecoveryStatus.REFUND_PENDING;
        if (returnsMoney && a.getWalletStatus() == WalletStatus.CREDITED && !reversals.reverseCredit(a, source, now)) {
            a.setRecovery(RecoveryStatus.ESCALATED, now);                // also from REFUND_PENDING, unlike escalate()
            keepDue(a, now);
            audit.record("payment_attempt", a.getId(), Actor.SYSTEM, "REVERSAL_EXCEEDS_BALANCE", Map.of("recovery", target.name(), "source", source));
            return;
        }
        a.setRecovery(target, now);
        audit.record("payment_attempt", a.getId(), provider, "RECOVERY_" + target.name(), Map.of("source", source));
    }

    /**
     * Claims a re-send of a never-confirmed initiation under the row locks and commits the lease BEFORE anything is sent,
     * so overlapping verifiers send at most once. See {@link PaymentAttempt#claimResend}.
     */
    @Transactional
    public boolean claimResend(UUID attemptId) {
        var a = locks.lockAttempt(attemptId).attempt();
        if (!a.claimResend(clock.instant(), props.notFoundGrace())) return false;
        audit.record("payment_attempt", attemptId, Actor.SYSTEM, "INITIATION_RESENT", Map.of("providerStatus", a.getProviderStatus().name()));
        return true;
    }

    /** No-op unless the attempt is still credit-eligible (it may have been credited or moved into a recovery meanwhile). */
    @Transactional
    public void markCreditFailed(UUID attemptId, String reason) {
        var a = locks.lockAttempt(attemptId).attempt(); var now = clock.instant();
        if (!a.isCreditEligible()) return;
        a.markCreditException(now, now.plus(props.unknownRecheck()));
        audit.record("payment_attempt", attemptId, Actor.SYSTEM, "WALLET_CREDIT_FAILED", Map.of("reason", reason));
    }

    private TransitionResult applyStatus(LockedAttempt locked, ProviderStatus reported, String source, Instant now) {
        var a = locked.attempt(); var id = a.getId(); var provider = Actor.provider(a.getProvider());
        var current = a.getProviderStatus();
        var t = a.applyProviderStatus(reported, now);
        switch (t) {
            case APPLIED -> {
                if (reported == ProviderStatus.FAILED) freeIntent(locked, now);
                audit.record("payment_attempt", id, provider, "PROVIDER_STATUS_" + reported, Map.of("source", source));
            }
            case CONFLICT -> {
                escalate(a, now);
                audit.record("payment_attempt", id, provider, "PROVIDER_STATUS_CONFLICT",
                             Map.of("current", current.name(), "reported", reported.name(), "source", source));
            }
            case REJECTED_REGRESSION -> audit.record("payment_attempt", id, provider, "STALE_STATUS_IGNORED",
                                                     Map.of("current", current.name(), "reported", reported.name(), "source", source));
            case NO_OP -> {}
        }
        // Positive provider evidence (it holds the payment) resolves the reconciliation an indeterminate initiation opened.
        boolean holding = reported == ProviderStatus.PENDING || reported == ProviderStatus.INITIATED;
        if (holding && (t == TransitionResult.APPLIED || t == TransitionResult.NO_OP) && a.getRecoveryStatus() == RecoveryStatus.RECONCILIATION_PENDING)
            a.setRecovery(RecoveryStatus.NONE, now);
        return t;
    }

    /** REFUND_PENDING stays due until confirmed; REFUNDED/REVERSED are settled for good (an escalation keeps its own check). */
    private void scheduleRecoveryCheck(PaymentAttempt a, Instant now) {
        switch (a.getRecoveryStatus()) {
            case REFUND_PENDING -> { if (a.getNextCheckAt() == null) a.scheduleCheck(now.plus(props.unknownRecheck())); }
            case REFUNDED, REVERSED -> a.scheduleCheck(null);
            default -> { }
        }
    }

    private static void escalate(PaymentAttempt a, Instant now) { a.escalate(now); keepDue(a, now); }

    /**
     * An escalated attempt must stay visible to the due-sweep (Week-3 case opener) even when a terminal status cleared
     * next_check_at; an already scheduled check is kept.
     */
    private static void keepDue(PaymentAttempt a, Instant now) { if (a.getNextCheckAt() == null) a.scheduleCheck(now); }

    private static boolean creditDue(PaymentAttempt a) { return a.getRecoveryStatus() != RecoveryStatus.ESCALATED && a.isCreditEligible(); }

    private static Instant later(Instant a, Instant b) { return a == null || b.isAfter(a) ? b : a; }

    /**
     * A verified FAILED resolves the pending reconciliation an indeterminate initiation opened, and frees the intent for a
     * new attempt — but only a cleanly failed one: an escalated/refunding attempt keeps the intent blocked.
     */
    private static void freeIntent(LockedAttempt locked, Instant now) {
        var a = locked.attempt();
        if (a.getRecoveryStatus() == RecoveryStatus.RECONCILIATION_PENDING) a.setRecovery(RecoveryStatus.NONE, now);
        if (a.getRecoveryStatus() == RecoveryStatus.NONE) locked.intent().reopen(now);
    }

    private static String mismatch(PaymentAttempt a, ProviderPaymentSnapshot s) {
        if (!a.getId().toString().equals(s.merchantReference())) return "merchantReference";
        if (a.getAmountPaise() != s.amountPaise()) return "amountPaise";
        if (!a.getCurrency().equals(s.currency())) return "currency";
        if (a.getProviderReference() != null && !a.getProviderReference().equals(s.providerReference())) return "providerReference";
        return null;
    }
}
