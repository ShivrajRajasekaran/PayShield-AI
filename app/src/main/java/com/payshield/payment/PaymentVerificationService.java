package com.payshield.payment;

import com.payshield.common.error.PayShieldException;
import com.payshield.payment.provider.LookupResult;
import com.payshield.payment.provider.PaymentProvider;
import com.payshield.payment.provider.ProviderPaymentRequest;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.payment.state.RecoveryStatus;
import com.payshield.payment.state.WalletStatus;
import java.time.Clock;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Authoritative status retrieval used by the customer "Check status" action and (later) by reconciliation. */
@Service
public class PaymentVerificationService {
    public enum Outcome { UPDATED, REINITIATED, PROVIDER_UNAVAILABLE, NO_CHANGE }
    private static final Set<ProviderStatus> NEVER_CONFIRMED = EnumSet.of(ProviderStatus.NOT_STARTED, ProviderStatus.INITIATED, ProviderStatus.UNKNOWN);

    private final PaymentAttemptRepository attempts; private final PaymentProvider provider; private final PaymentSettlement settlement;
    private final PaymentStateService state; private final PaymentProperties props; private final Clock clock;

    PaymentVerificationService(PaymentAttemptRepository attempts, PaymentProvider provider, PaymentSettlement settlement,
                               PaymentStateService state, PaymentProperties props, Clock clock) {
        this.attempts = attempts; this.provider = provider; this.settlement = settlement; this.state = state; this.props = props; this.clock = clock;
    }

    /**
     * Never call inside a transaction: may perform HTTP. A resolved attempt needs no provider call; a verified success that
     * only lacks its credit is credited WITHOUT asking the provider again; anything else is looked up.
     */
    public Outcome verify(UUID attemptId) {
        var a = attempts.findById(attemptId).orElseThrow(PayShieldException::notFound);
        if (isResolved(a)) return Outcome.NO_CHANGE;
        if (a.isCreditEligible()) { settlement.creditSafely(attemptId); return Outcome.UPDATED; }
        return switch (provider.lookup(attemptId.toString())) {
            case LookupResult.Found f -> { settlement.settle(attemptId, f.snapshot(), "LOOKUP"); yield Outcome.UPDATED; }
            case LookupResult.NotFound nf -> reinitiateIfSafe(a);
            case LookupResult.Unavailable u -> Outcome.PROVIDER_UNAVAILABLE;
        };
    }

    private static boolean isResolved(PaymentAttempt a) {
        return a.getProviderStatus() == ProviderStatus.FAILED
            || (a.getProviderStatus() == ProviderStatus.SUCCEEDED && (a.getWalletStatus() == WalletStatus.CREDITED || a.getWalletStatus() == WalletStatus.REVERSED))
            || a.getRecoveryStatus() == RecoveryStatus.REVERSED || a.getRecoveryStatus() == RecoveryStatus.REFUNDED;
    }

    /**
     * The provider has no record of a never-confirmed attempt past the grace period, so it never received it. Re-sending
     * with the attempt's SAME idempotency key is safe: if the first request did land meanwhile, the provider replays it.
     */
    private Outcome reinitiateIfSafe(PaymentAttempt a) {
        boolean graceElapsed = clock.instant().isAfter(a.getCreatedAt().plus(props.notFoundGrace()));
        if (!NEVER_CONFIRMED.contains(a.getProviderStatus()) || !graceElapsed) return Outcome.NO_CHANGE;
        var result = provider.initiate(new ProviderPaymentRequest(a.getId().toString(), a.getAmountPaise(), a.getCurrency()), a.getIdempotencyKey());
        if (state.recordInitiation(a.getId(), result)) settlement.creditSafely(a.getId());
        return Outcome.REINITIATED;
    }
}
