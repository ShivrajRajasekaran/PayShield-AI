package com.payshield.payment.provider.razorpay;

import com.payshield.payment.provider.RecoveryEvidence;
import com.payshield.payment.state.ProviderStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Razorpay's view of one order and its payments → PayShield's provider facts. Only CAPTURED money counts as success: an
 * authorized-but-uncaptured payment is still pending (Razorpay auto-refunds it if it is never captured). An order nobody paid
 * becomes FAILED only after {@code abandonAfter}, so a customer still in the checkout window is never failed early.
 */
public final class RazorpayStatusMapping {
    public record Order(String id, long amountPaise, String currency, Instant createdAt) {}
    public record Payment(String status, long amountPaise, String currency, String refundStatus) {}
    public record Mapped(ProviderStatus status, RecoveryEvidence recovery, long amountPaise, String currency) {}

    private RazorpayStatusMapping() {}

    public static Mapped map(Order order, List<Payment> payments, Instant now, Duration abandonAfter) {
        for (var p : payments)
            if ("captured".equals(p.status()) || "refunded".equals(p.status()))
                return new Mapped(ProviderStatus.SUCCEEDED, recovery(p), p.amountPaise(), p.currency());
        if (payments.stream().anyMatch(p -> "authorized".equals(p.status())))
            return new Mapped(ProviderStatus.PENDING, RecoveryEvidence.NONE, order.amountPaise(), order.currency());
        boolean abandoned = !now.isBefore(order.createdAt().plus(abandonAfter));
        return new Mapped(abandoned ? ProviderStatus.FAILED : ProviderStatus.PENDING, RecoveryEvidence.NONE, order.amountPaise(), order.currency());
    }

    /** A fully refunded payment is REFUNDED; a partial refund keeps the case open for review rather than looking settled. */
    private static RecoveryEvidence recovery(Payment p) {
        if ("refunded".equals(p.status()) || "full".equals(p.refundStatus())) return RecoveryEvidence.REFUNDED;
        if ("partial".equals(p.refundStatus())) return RecoveryEvidence.REFUND_PENDING;
        return RecoveryEvidence.NONE;
    }
}
