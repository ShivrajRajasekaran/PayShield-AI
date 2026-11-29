package com.payshield.reconciliation;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.payment.PaymentAttempt;
import com.payshield.payment.PaymentLocks;
import com.payshield.payment.PaymentVerificationService.Outcome;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.payment.state.RecoveryStatus;
import com.payshield.payment.state.WalletStatus;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persists reconciliation outcomes and admin actions. Every method is one short transaction in the global lock order
 * intent → attempt → case and performs no network I/O; the provider call happens between claim and {@link #complete}.
 */
@Service
public class ReconciliationService {
    private final ReconciliationCaseRepository cases; private final PaymentLocks locks; private final ReconciliationProperties props;
    private final AuditLog audit; private final Clock clock;

    ReconciliationService(ReconciliationCaseRepository cases, PaymentLocks locks, ReconciliationProperties props, AuditLog audit, Clock clock) {
        this.cases = cases; this.locks = locks; this.props = props; this.audit = audit; this.clock = clock;
    }

    /**
     * Records the result of a check, re-validated under the locks: returns false (and changes nothing) if this worker's lease
     * was lost meanwhile. A resolved attempt closes the case; otherwise it is rescheduled with capped exponential backoff,
     * and past the SLA the CASE is escalated for a person. That escalation is operational, not contradicted evidence, so the
     * attempt is not frozen: a late verified success is still credited and then closes the case.
     */
    @Transactional
    public boolean complete(UUID caseId, String owner, Outcome outcome) {
        UUID attemptId = cases.findAttemptIdById(caseId).orElseThrow(PayShieldException::notFound);
        var a = locks.lockAttempt(attemptId).attempt();
        var c = cases.findByIdForUpdate(caseId).orElseThrow(PayShieldException::notFound);
        var now = clock.instant();
        if (c.getStatus() == ReconciliationCase.Status.RESOLVED || !c.heldBy(owner, now)) return false;
        if (resolved(a)) {
            c.resolve(now);
            a.scheduleCheck(null);
            audit.record("reconciliation_case", caseId, Actor.SYSTEM, "CASE_RESOLVED",
                         Map.of("attemptId", attemptId.toString(), "retries", c.getRetryCount()));
            return true;
        }
        c.retryLater(now.plus(props.backoff(c.getRetryCount() + 1)), outcome == Outcome.PROVIDER_UNAVAILABLE ? "PROVIDER_UNAVAILABLE" : null, now);
        var age = Duration.between(c.getCreatedAt(), now);
        if (age.compareTo(props.escalateAfter()) >= 0 && c.escalate(now))
            audit.record("reconciliation_case", caseId, Actor.SYSTEM, "CASE_ESCALATED",
                         Map.of("attemptId", attemptId.toString(), "reason", "SLA_BREACHED", "ageMinutes", age.toMinutes(), "retries", c.getRetryCount()));
        return true;
    }

    /** Settled by verified facts. An ESCALATED attempt never closes on its own: a person must look at it. */
    static boolean resolved(PaymentAttempt a) {
        if (a.getRecoveryStatus() == RecoveryStatus.ESCALATED || a.getRecoveryStatus() == RecoveryStatus.REFUND_PENDING) return false;
        return a.getProviderStatus() == ProviderStatus.FAILED
            || (a.getProviderStatus() == ProviderStatus.SUCCEEDED && a.getWalletStatus() == WalletStatus.CREDITED)
            || a.getRecoveryStatus() == RecoveryStatus.REVERSED || a.getRecoveryStatus() == RecoveryStatus.REFUNDED;
    }

    /** Queues a check now (next worker run). On a disputed attempt it allows ONE evidence lookup; it never credits. */
    @Transactional
    public void adminRecheck(UUID caseId, UUID adminId) {
        var c = lockOpen(caseId);
        var actor = Actor.admin(adminId);
        c.requestRecheck(actor.id(), clock.instant());
        audit.record("reconciliation_case", caseId, actor, "ADMIN_RECHECK_QUEUED", Map.of("attemptId", c.getAttemptId().toString()));
    }

    /**
     * Hands the case to a person and freezes the attempt (no automatic credit; the customer sees Under review). There is
     * deliberately no "mark paid": only verified provider evidence moves money. The note is free text, bounded to 200 chars.
     */
    @Transactional
    public void adminEscalate(UUID caseId, UUID adminId, String note) {
        UUID attemptId = cases.findAttemptIdById(caseId).orElseThrow(PayShieldException::notFound);
        var a = locks.lockAttempt(attemptId).attempt();
        var c = cases.findByIdForUpdate(caseId).orElseThrow(PayShieldException::notFound);
        requireUnresolved(c);
        var now = clock.instant();
        c.escalate(now);
        a.escalate(now);
        String trimmed = note == null ? "" : note.strip();
        audit.record("reconciliation_case", caseId, Actor.admin(adminId), "ADMIN_ESCALATED",
                     Map.of("attemptId", attemptId.toString(), "note", trimmed.substring(0, Math.min(200, trimmed.length()))));
    }

    private ReconciliationCase lockOpen(UUID caseId) {
        UUID attemptId = cases.findAttemptIdById(caseId).orElseThrow(PayShieldException::notFound);
        locks.lockAttempt(attemptId);
        var c = cases.findByIdForUpdate(caseId).orElseThrow(PayShieldException::notFound);
        requireUnresolved(c);
        return c;
    }

    private static void requireUnresolved(ReconciliationCase c) {
        if (c.getStatus() == ReconciliationCase.Status.RESOLVED)
            throw new PayShieldException(ErrorCode.CASE_RESOLVED, "This case is already resolved.");
    }
}
