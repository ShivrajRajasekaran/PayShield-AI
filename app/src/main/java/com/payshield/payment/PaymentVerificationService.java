package com.payshield.payment;

import com.payshield.common.error.PayShieldException;
import com.payshield.payment.provider.LookupResult;
import com.payshield.payment.provider.PaymentProviders;
import com.payshield.payment.provider.ProviderPaymentRequest;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.payment.state.RecoveryStatus;
import com.payshield.payment.state.WalletStatus;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Authoritative status retrieval used by the customer "Check status" action and (later) by reconciliation. */
@Service
public class PaymentVerificationService {
    public enum Outcome { UPDATED, REINITIATED, PROVIDER_UNAVAILABLE, NO_CHANGE }

    private final PaymentAttemptRepository attempts; private final PaymentProviders providers; private final PaymentSettlement settlement;
    private final PaymentStateService state;

    PaymentVerificationService(PaymentAttemptRepository attempts, PaymentProviders providers, PaymentSettlement settlement,
                               PaymentStateService state) {
        this.attempts = attempts; this.providers = providers; this.settlement = settlement; this.state = state;
    }

    /** Always the provider this attempt was made with, with the reference it recorded at initiation. */
    private LookupResult lookup(PaymentAttempt a) {
        return providers.of(a.getProvider()).lookup(a.getId().toString(), a.getProviderReference());
    }

    /**
     * Never call inside a transaction: may perform HTTP. An escalated attempt is left to an operator (no HTTP, no credit, no
     * audit); a resolved attempt needs no provider call; a verified success that only lacks its credit is credited WITHOUT
     * asking the provider again; anything else is looked up.
     */
    public Outcome verify(UUID attemptId) {
        var a = attempts.findById(attemptId).orElseThrow(PayShieldException::notFound);
        if (a.getRecoveryStatus() == RecoveryStatus.ESCALATED || isResolved(a)) return Outcome.NO_CHANGE;
        if (a.isCreditEligible()) { settlement.creditSafely(attemptId); return Outcome.UPDATED; }
        return switch (lookup(a)) {
            case LookupResult.Found f -> { settlement.settle(attemptId, f.snapshot(), "LOOKUP"); yield Outcome.UPDATED; }
            case LookupResult.NotFound nf -> reinitiateIfSafe(a);
            case LookupResult.Unavailable u -> Outcome.PROVIDER_UNAVAILABLE;
        };
    }

    /**
     * An operator-requested check. Like {@link #verify}, except that an ESCALATED attempt is looked up once to refresh its
     * evidence: the status is applied monotonically and audited, but escalation still blocks any credit, and a provider
     * "not found" never triggers a re-send for a disputed attempt. Never call inside a transaction: performs HTTP.
     */
    public Outcome verifyRequested(UUID attemptId) {
        var a = attempts.findById(attemptId).orElseThrow(PayShieldException::notFound);
        if (a.getRecoveryStatus() != RecoveryStatus.ESCALATED) return verify(attemptId);
        return switch (lookup(a)) {
            case LookupResult.Found f -> { settlement.settle(attemptId, f.snapshot(), "ADMIN_RECHECK"); yield Outcome.UPDATED; }
            case LookupResult.NotFound nf -> Outcome.NO_CHANGE;
            case LookupResult.Unavailable u -> Outcome.PROVIDER_UNAVAILABLE;
        };
    }

    /** A refund still pending is never resolved: it is looked up until the provider confirms (or denies) it. */
    private static boolean isResolved(PaymentAttempt a) {
        if (a.getRecoveryStatus() == RecoveryStatus.REFUND_PENDING) return false;
        return a.getProviderStatus() == ProviderStatus.FAILED
            || (a.getProviderStatus() == ProviderStatus.SUCCEEDED && (a.getWalletStatus() == WalletStatus.CREDITED || a.getWalletStatus() == WalletStatus.REVERSED))
            || a.getRecoveryStatus() == RecoveryStatus.REVERSED || a.getRecoveryStatus() == RecoveryStatus.REFUNDED;
    }

    /**
     * The provider has no record of a never-confirmed attempt past the grace period, so it never received it. Re-sending
     * with the attempt's SAME idempotency key is safe: if the first request did land meanwhile, the provider replays it.
     * The re-send is claimed (state re-checked, lease taken) in a committed transaction first; a lost claim changes nothing.
     */
    private Outcome reinitiateIfSafe(PaymentAttempt a) {
        if (!state.claimResend(a.getId())) return Outcome.NO_CHANGE;
        var result = providers.of(a.getProvider()).initiate(new ProviderPaymentRequest(a.getId().toString(), a.getAmountPaise(), a.getCurrency()), a.getIdempotencyKey());
        if (state.recordInitiation(a.getId(), result)) settlement.creditSafely(a.getId());
        return Outcome.REINITIATED;
    }
}
