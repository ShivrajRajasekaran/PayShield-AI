package com.payshield.payment;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.identity.CustomerPrincipal;
import com.payshield.payment.provider.razorpay.RazorpayPaymentProvider;
import com.payshield.payment.provider.razorpay.RazorpayProperties;
import com.payshield.payment.provider.razorpay.RazorpaySignatures;
import com.payshield.payment.state.ProviderStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Razorpay Checkout for a top-up. {@code GET …/checkout} gives the browser what Checkout needs (public key id and order id)
 * while a Razorpay attempt waits for the customer. {@code POST …/checkout/confirm} accepts Checkout's success callback: the
 * order id must be the one WE recorded, the signature must verify with the key secret, and even then nothing is credited
 * until Razorpay's API reports the payment captured (an authoritative lookup through the normal verification path).
 */
@RestController
@RequestMapping("/api/v1/topups/{id}/checkout")
@ConditionalOnProperty(name = "payshield.provider.razorpay.enabled", havingValue = "true")
@Tag(name = "Top-ups")
class RazorpayCheckoutController {
    private static final Logger log = LoggerFactory.getLogger(RazorpayCheckoutController.class);

    record Checkout(String provider, String keyId, String orderId, long amountPaise, String currency, String name, boolean testMode) {}
    record Confirm(@NotBlank @Size(max = 64) String razorpayPaymentId, @NotBlank @Size(max = 64) String razorpayOrderId,
                   @NotBlank @Size(max = 128) String razorpaySignature) {}

    private final TopupService topups; private final PaymentAttemptRepository attempts; private final PaymentVerificationService verification;
    private final RazorpayProperties props;

    RazorpayCheckoutController(TopupService topups, PaymentAttemptRepository attempts, PaymentVerificationService verification, RazorpayProperties props) {
        this.topups = topups; this.attempts = attempts; this.verification = verification; this.props = props;
    }

    @GetMapping
    @Operation(summary = "Razorpay Checkout details for a top-up awaiting payment")
    @ApiResponse(responseCode = "404", description = "No Razorpay payment is waiting for the customer on this top-up.")
    Checkout checkout(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id) {
        topups.get(me.id(), id);                                         // ownership first: a stranger gets 404
        var a = awaitingCustomer(id);
        return new Checkout(RazorpayPaymentProvider.NAME, props.keyId(), a.getProviderReference(), a.getAmountPaise(), a.getCurrency(),
                            props.checkoutName(), props.testMode());
    }

    @PostMapping("/confirm")
    @Operation(summary = "Confirm Razorpay Checkout's success callback",
        description = "Verifies the checkout signature, then asks Razorpay for the payment status. Credits only captured money.")
    @ApiResponse(responseCode = "400", description = "`CHECKOUT_INVALID`: the order or signature does not match this top-up's payment.")
    TopupViews.TopupView confirm(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id, @Valid @RequestBody Confirm body) {
        topups.get(me.id(), id);
        var a = attempts.findLiveByIntentId(id).filter(x -> RazorpayPaymentProvider.NAME.equals(x.getProvider()))
            .orElseThrow(PayShieldException::notFound);
        if (!body.razorpayOrderId().equals(a.getProviderReference())
            || !RazorpaySignatures.checkoutValid(props.keySecret(), a.getProviderReference(), body.razorpayPaymentId(), body.razorpaySignature())) {
            log.warn("razorpay checkout confirm refused attempt={} reason={}", a.getId(),
                     body.razorpayOrderId().equals(a.getProviderReference()) ? "SIGNATURE_MISMATCH" : "ORDER_MISMATCH");
            throw new PayShieldException(ErrorCode.CHECKOUT_INVALID, "This payment confirmation does not match the top-up.");
        }
        verification.verify(a.getId());                                 // Razorpay's word, not the browser's
        return topups.get(me.id(), id);
    }

    /** The live Razorpay attempt with an order, not yet settled by the provider. */
    private PaymentAttempt awaitingCustomer(UUID intentId) {
        return attempts.findLiveByIntentId(intentId)
            .filter(a -> RazorpayPaymentProvider.NAME.equals(a.getProvider()) && a.getProviderReference() != null)
            .filter(a -> a.getProviderStatus() != ProviderStatus.SUCCEEDED && a.getProviderStatus() != ProviderStatus.FAILED)
            .orElseThrow(PayShieldException::notFound);
    }
}
