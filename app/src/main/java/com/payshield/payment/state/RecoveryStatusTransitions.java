package com.payshield.payment.state;

/**
 * Recovery dimension (§10): forward only. Verified money-return outcomes (REFUNDED, REVERSED) are final; a pending refund
 * can only resolve or escalate; an ESCALATED case still records verified money-return evidence but never falls back to
 * NONE/RECONCILIATION_PENDING (only an authorised resolution clears it). RECONCILIATION_PENDING → NONE is a case resolving.
 * Setting the current value is a no-op and always allowed.
 */
public final class RecoveryStatusTransitions {
    private RecoveryStatusTransitions() {}

    public static boolean allowed(RecoveryStatus from, RecoveryStatus to) {
        if (from == to) return true;
        return switch (from) {
            case REFUNDED, REVERSED -> false;
            case REFUND_PENDING -> to == RecoveryStatus.REFUNDED || to == RecoveryStatus.REVERSED || to == RecoveryStatus.ESCALATED;
            case ESCALATED -> to == RecoveryStatus.REFUND_PENDING || to == RecoveryStatus.REFUNDED || to == RecoveryStatus.REVERSED;
            case NONE, RECONCILIATION_PENDING -> true;
        };
    }
}
