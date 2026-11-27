package com.payshield.payment.state;

/** Customer-facing status; copy is from spec §10 and is the ONLY wording the UI may use for these states. */
public enum CustomerView {
    AWAITING_PAYMENT("Ready to pay", "Check payment health, then pay to add money.", "neutral", "bi-wallet2"),
    VERIFYING("Verifying", "Payment status is being verified. Do not retry this top-up yet.", "pending", "bi-hourglass-split"),
    PENDING("Pending", "Payment confirmation pending.", "pending", "bi-hourglass-split"),
    PAID_CREDIT_PENDING("Paid · crediting", "Payment confirmed; wallet credit is being resolved.", "pending", "bi-arrow-repeat"),
    COMPLETED("Completed", "Wallet credited successfully.", "success", "bi-check-circle"),
    FAILED("Failed", "Payment failed; check reversal status if money was deducted.", "danger", "bi-x-circle"),
    REVERSED("Reversed", "Reversal confirmed by the provider.", "neutral", "bi-arrow-counterclockwise"),
    REFUND_PENDING("Refund pending", "Refund requested; not yet confirmed by the provider.", "warning", "bi-hourglass"),
    REFUNDED("Refunded", "Refund confirmed by the provider.", "neutral", "bi-arrow-counterclockwise"),
    UNDER_REVIEW("Under review", "Our team is reviewing this payment. Do not pay again for this top-up.", "warning", "bi-life-preserver"),
    EXPIRED("Expired", "This top-up expired before payment. Start a new one.", "neutral", "bi-clock");

    public final String label, message, tone, icon;

    CustomerView(String label, String message, String tone, String icon) {
        this.label = label;
        this.message = message;
        this.tone = tone;
        this.icon = icon;
    }

    public String getLabel() { return label; }
    public String getMessage() { return message; }
    public String getTone() { return tone; }
    public String getIcon() { return icon; }

    /** Verified recovery outcomes win; an escalation hides everything except a verified, credited payment. */
    public static CustomerView derive(ProviderStatus p, WalletStatus w, RecoveryStatus r) {
        return switch (r) {
            case REFUNDED -> REFUNDED;
            case REVERSED -> REVERSED;
            case REFUND_PENDING -> REFUND_PENDING;
            // Deliberate: the common escalation is an aged UNKNOWN that was later verified and credited, so a verified
            // credit shows COMPLETED. Known limitation: these three facts cannot express a contradicted success (provider
            // FAILED after credit, reversal exceeding balance); Week-3 reconciliation must carry an escalation reason so
            // disputed cases render UNDER_REVIEW.
            case ESCALATED -> p == ProviderStatus.SUCCEEDED && w == WalletStatus.CREDITED ? COMPLETED : UNDER_REVIEW;
            case NONE, RECONCILIATION_PENDING -> switch (p) {
                case NOT_STARTED, INITIATED, UNKNOWN -> VERIFYING;
                case PENDING -> PENDING;
                case SUCCEEDED -> switch (w) {
                    case CREDITED -> COMPLETED;
                    case NOT_CREDITED, CREDIT_EXCEPTION -> PAID_CREDIT_PENDING;
                    // A reversed credit without a recovery outcome would leave "credit is being resolved" up forever.
                    case REVERSED -> UNDER_REVIEW;
                };
                case FAILED -> FAILED;
            };
        };
    }
}
