package com.payshield.payment;

import com.payshield.common.money.Money;
import com.payshield.payment.state.CustomerView;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.payment.state.RecoveryStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public final class TopupViews {
    private TopupViews() {}

    public record AttemptView(UUID id, String providerReference, String providerStatus, String walletStatus, String recoveryStatus,
                              Instant createdAt, Instant providerVerifiedAt, String provider) {
        static AttemptView of(PaymentAttempt a) {
            return new AttemptView(a.getId(), a.getProviderReference(), a.getProviderStatus().name(), a.getWalletStatus().name(),
                                   a.getRecoveryStatus().name(), a.getCreatedAt(), a.getProviderVerifiedAt(), a.getProvider());
        }
    }

    /** {@code canPay} is the server's word on whether the Pay button may be shown; the UI never decides this itself. */
    public record TopupView(UUID id, long amountPaise, BigDecimal amount, String amountFormatted, String currency, String status,
                            Instant createdAt, Instant expiresAt, CustomerView view, String message, boolean canPay, AttemptView attempt) {}

    /**
     * Only a cleanly failed attempt (FAILED, no recovery under way) frees the intent: it may be paid again, and expiry
     * may hide it. Any other attempt keeps its own view, so EXPIRED never masks money at risk (refund pending, review...).
     * An OPEN intent past expiry shows EXPIRED before the sweeper flips its status.
     * An intent with no attempt that is neither OPEN nor EXPIRED is an anomaly (no attempt explains it): it shows EXPIRED
     * past expiry, otherwise UNDER_REVIEW — never "Ready to pay" next to canPay = false.
     * Only the current attempt is considered ({@link PaymentAttemptRepository#findCurrentByIntentId}: the live one, else the
     * latest); Week-3 reconciliation must block paying if ANY attempt on the intent is
     * ESCALATED/REFUND_PENDING.
     */
    static final String EXPIRED_AFTER_FAILURE = "This top-up expired after a failed payment. Start a new one to add money.";

    public static TopupView of(TopupIntent i, PaymentAttempt latest, Instant now) {
        boolean freed = latest == null
            || (latest.getProviderStatus() == ProviderStatus.FAILED && latest.getRecoveryStatus() == RecoveryStatus.NONE);
        boolean expired = i.getStatus() == IntentStatus.EXPIRED || (i.getStatus() == IntentStatus.OPEN && !i.isPayable(now));
        CustomerView view = freed && expired ? CustomerView.EXPIRED
            : latest != null ? latest.view()
            : i.getStatus() == IntentStatus.OPEN ? CustomerView.AWAITING_PAYMENT
            : now.isBefore(i.getExpiresAt()) ? CustomerView.UNDER_REVIEW : CustomerView.EXPIRED;
        boolean canPay = freed && i.isPayable(now);
        // EXPIRED's own copy says "before payment": untrue once a (failed) attempt exists
        String message = view == CustomerView.EXPIRED && latest != null ? EXPIRED_AFTER_FAILURE : view.message;
        return new TopupView(i.getId(), i.getAmountPaise(), Money.toRupees(i.getAmountPaise()), Money.formatInr(i.getAmountPaise()),
                             i.getCurrency(), i.getStatus().name(), i.getCreatedAt(), i.getExpiresAt(), view, message, canPay,
                             latest == null ? null : AttemptView.of(latest));
    }
}
