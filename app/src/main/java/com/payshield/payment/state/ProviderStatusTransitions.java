package com.payshield.payment.state;

public final class ProviderStatusTransitions {
    private ProviderStatusTransitions() {}

    /** Duplicate/out-of-order evidence can never move a payment backwards; contradictory terminals escalate. */
    public static TransitionResult evaluate(ProviderStatus from, ProviderStatus to) {
        if (from == to) return TransitionResult.NO_OP;
        if (from.isTerminal()) return to.isTerminal() ? TransitionResult.CONFLICT : TransitionResult.REJECTED_REGRESSION;
        return to.rank > from.rank ? TransitionResult.APPLIED : TransitionResult.REJECTED_REGRESSION;
    }
}
