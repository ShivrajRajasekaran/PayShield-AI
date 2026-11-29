package com.payshield.webhook;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.Problems;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Provider callbacks. Authenticated by HMAC over the raw body, never by session (CSRF is exempted for this route only).
 * The body is read as bytes, bounded, BEFORE any parsing; every authentication failure gets the same 401.
 */
@RestController
@Tag(name = "Provider webhooks", description = "Signed provider callbacks. Stored before processing, deduplicated, applied monotonically.")
class WebhookController {
    private final WebhookInbox inbox; private final WebhookProperties props; private final RazorpayWebhookInbox razorpay;
    WebhookController(WebhookInbox inbox, WebhookProperties props, org.springframework.beans.factory.ObjectProvider<RazorpayWebhookInbox> razorpay) {
        this.inbox = inbox; this.props = props; this.razorpay = razorpay.getIfAvailable();
    }

    @PostMapping(path = "/api/v1/webhooks/{provider}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Receive a provider event", description = "For providers only. The signature is verified over the raw bytes before parsing. "
        + "A 2xx means stored, or a harmless duplicate or quarantined event: the provider stops retrying. A 5xx means processing failed and a retry is reprocessed.")
    @ApiResponses({@ApiResponse(responseCode = "200", description = "Accepted, duplicate or quarantined. No body."),
                   @ApiResponse(responseCode = "401", description = "`UNAUTHENTICATED`: missing, malformed, stale or wrong signature."),
                   @ApiResponse(responseCode = "404", description = "Unknown provider."),
                   @ApiResponse(responseCode = "413", description = "Body larger than 64 KiB.")})
    ResponseEntity<ProblemDetail> receive(@PathVariable String provider,
                                          @RequestHeader(name = "PayShield-Signature", required = false) String signature,
                                          HttpServletRequest request) throws IOException {
        boolean isRazorpay = razorpay != null && com.payshield.payment.provider.razorpay.RazorpayPaymentProvider.NAME.equals(provider);
        if (!isRazorpay && !WebhookInbox.knows(provider)) return problem(ErrorCode.NOT_FOUND, "Resource not found.");
        if (request.getContentLengthLong() > props.maxBodyBytes()) return tooLarge();
        byte[] body = request.getInputStream().readNBytes(props.maxBodyBytes() + 1);   // a chunked body has no length header
        if (body.length > props.maxBodyBytes()) return tooLarge();
        var outcome = isRazorpay ? razorpay.receive(request.getHeader("X-Razorpay-Signature"), request.getHeader("x-razorpay-event-id"), body)
                                 : inbox.receive(provider, signature, body);
        return switch (outcome) {
            case ACCEPTED, DUPLICATE -> ResponseEntity.ok().build();
            case UNAUTHENTICATED -> problem(ErrorCode.UNAUTHENTICATED, "Webhook signature verification failed.");
            case MALFORMED -> problem(ErrorCode.VALIDATION_FAILED, "Webhook payload is not a valid event.");
            case UNKNOWN_PROVIDER -> problem(ErrorCode.NOT_FOUND, "Resource not found.");
        };
    }

    private static ResponseEntity<ProblemDetail> tooLarge() {
        var pd = Problems.of(ErrorCode.VALIDATION_FAILED, "Webhook payload is too large.");
        pd.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
        return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(pd);
    }

    private static ResponseEntity<ProblemDetail> problem(ErrorCode code, String detail) {
        return ResponseEntity.status(code.status).body(Problems.of(code, detail));
    }
}
