package com.payshield.payment;

import com.payshield.common.money.Money;
import com.payshield.payment.state.CustomerView;
import com.payshield.payment.state.ProviderStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public final class TopupViews {
    private TopupViews() {}

    public record AttemptView(UUID id, String providerReference, String providerStatus, String walletStatus, String recoveryStatus,
                              Instant createdAt, Instant providerVerifiedAt) {
        static AttemptView of(PaymentAttempt a) {
            return new AttemptView(a.getId(), a.getProviderReference(), a.getProviderStatus().name(), a.getWalletStatus().name(),
                                   a.getRecoveryStatus().name(), a.getCreatedAt(), a.getProviderVerifiedAt());
        }
    }

    /** {@code canPay} is the server's word on whether the Pay button may be shown; the UI never decides this itself. */
    public record TopupView(UUID id, long amountPaise, BigDecimal amount, String amountFormatted, String currency, String status,
                            Instant createdAt, Instant expiresAt, CustomerView view, String message, boolean canPay, AttemptView attempt) {}

    /**
     * An unpaid intent past its expiry shows EXPIRED even before the sweeper flips its status, so "Ready to pay" is
     * never shown next to {@code canPay = false}.
     */
    public static TopupView of(TopupIntent i, PaymentAttempt latest, Instant now) {
        CustomerView view = i.getStatus() == IntentStatus.EXPIRED || (latest == null && !i.isPayable(now)) ? CustomerView.EXPIRED
            : latest == null ? CustomerView.AWAITING_PAYMENT : latest.view();
        boolean canPay = i.isPayable(now) && (latest == null || latest.getProviderStatus() == ProviderStatus.FAILED);
        return new TopupView(i.getId(), i.getAmountPaise(), Money.toRupees(i.getAmountPaise()), Money.formatInr(i.getAmountPaise()),
                             i.getCurrency(), i.getStatus().name(), i.getCreatedAt(), i.getExpiresAt(), view, view.message, canPay,
                             latest == null ? null : AttemptView.of(latest));
    }
}
