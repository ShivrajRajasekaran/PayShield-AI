package com.payshield.payment.state;

/**
 * Wallet-credit dimension (§10): forward only. NOT_CREDITED → CREDIT_EXCEPTION ↺ → CREDITED → REVERSED (compensating entry).
 * Internal writes, not provider evidence: a refused move is a bug, so callers throw rather than classify it.
 */
public final class WalletStatusTransitions {
    private WalletStatusTransitions() {}

    public static boolean allowed(WalletStatus from, WalletStatus to) {
        return switch (from) {
            case NOT_CREDITED -> to == WalletStatus.CREDITED || to == WalletStatus.CREDIT_EXCEPTION;
            case CREDIT_EXCEPTION -> to == WalletStatus.CREDITED || to == WalletStatus.CREDIT_EXCEPTION;   // a retry may fail again
            case CREDITED -> to == WalletStatus.REVERSED;
            case REVERSED -> false;
        };
    }
}
