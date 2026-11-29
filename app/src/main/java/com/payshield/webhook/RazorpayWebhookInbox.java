package com.payshield.webhook;

import com.payshield.payment.IdempotencyKeys;
import com.payshield.payment.PaymentAttemptRepository;
import com.payshield.payment.PaymentVerificationService;
import com.payshield.payment.provider.razorpay.RazorpayPaymentProvider;
import com.payshield.payment.provider.razorpay.RazorpayProperties;
import com.payshield.payment.provider.razorpay.RazorpaySignatures;
import com.payshield.webhook.ProviderEventStore.Status;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Razorpay webhooks: authenticate the raw bytes ({@code X-Razorpay-Signature}, webhook secret) → identify the order → store
 * and dedupe in the inbox ({@code x-razorpay-event-id}) → claim → <b>ask Razorpay's API</b> and settle from its answer.
 * A verified webhook is a trigger, never the evidence: whatever the event type or arrival order, the credit comes from the
 * same authoritative lookup as "Check status" and reconciliation, so monotonic state and exactly-once credit hold unchanged.
 * Runs outside any transaction (the lookup is HTTP).
 */
@Service
@ConditionalOnProperty(name = "payshield.provider.razorpay.enabled", havingValue = "true")
public class RazorpayWebhookInbox {
    private static final Logger log = LoggerFactory.getLogger(RazorpayWebhookInbox.class);
    private static final Pattern EVENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final String PROVIDER = RazorpayPaymentProvider.NAME;

    private final RazorpayProperties props; private final ProviderEventStore events; private final WebhookRejections rejections;
    private final PaymentAttemptRepository attempts; private final PaymentVerificationService verification; private final JsonMapper json;
    private final Clock clock; private final MeterRegistry meters;

    RazorpayWebhookInbox(RazorpayProperties props, ProviderEventStore events, WebhookRejections rejections, PaymentAttemptRepository attempts,
                         PaymentVerificationService verification, JsonMapper json, Clock clock, MeterRegistry meters) {
        this.props = props; this.events = events; this.rejections = rejections; this.attempts = attempts; this.verification = verification;
        this.json = json; this.clock = clock; this.meters = meters;
    }

    public WebhookInbox.Outcome receive(String signature, String eventId, byte[] rawBody) {
        var outcome = process(signature, eventId, rawBody);
        meters.counter("payshield.webhook.received", "provider", PROVIDER, "outcome", outcome.name()).increment();
        return outcome;
    }

    private WebhookInbox.Outcome process(String signature, String eventId, byte[] rawBody) {
        var now = clock.instant();
        String hash = IdempotencyKeys.sha256Bytes(rawBody);
        if (!props.webhooksConfigured()) return refuse("NO_WEBHOOK_SECRET", hash, WebhookInbox.Outcome.UNAUTHENTICATED);
        if (!RazorpaySignatures.webhookValid(props.webhookSecret(), rawBody, signature))
            return refuse("SIGNATURE_MISMATCH", hash, WebhookInbox.Outcome.UNAUTHENTICATED);
        if (eventId == null || !EVENT_ID.matcher(eventId).matches()) return refuse("MALFORMED", hash, WebhookInbox.Outcome.MALFORMED);

        JsonNode root;
        try { root = json.readTree(rawBody); }
        catch (JacksonException e) { return refuse("MALFORMED", hash, WebhookInbox.Outcome.MALFORMED); }   // never log parser text
        String type = text(root, "event");
        if (type == null || type.length() > 32) return refuse("MALFORMED", hash, WebhookInbox.Outcome.MALFORMED);
        String orderId = orderId(root);
        Instant occurred = root.path("created_at").canConvertToLong() ? Instant.ofEpochSecond(root.path("created_at").asLong()) : null;

        UUID attemptId = orderId == null ? null
            : attempts.findByProviderAndProviderReference(PROVIDER, orderId).map(a -> a.getId()).orElse(null);
        var stored = events.upsert(PROVIDER, eventId, type, occurred, attemptId, hash, now);
        if (!stored.inserted() && !stored.payloadHash().equals(hash)) {
            log.warn("razorpay webhook event={} reused with a different payload; not applied", eventId);
            return refuse("EVENT_ID_REUSED", hash, WebhookInbox.Outcome.DUPLICATE);
        }
        if (!events.claim(stored.id(), now, now.plus(WebhookInbox.CLAIM))) {
            log.info("razorpay webhook event={} outcome=DUPLICATE", eventId);
            return WebhookInbox.Outcome.DUPLICATE;
        }
        if (attemptId == null) return settled(eventId, stored.id(), orderId == null ? Status.IGNORED : Status.QUARANTINED,
                                              orderId == null ? "NO_ORDER" : "UNKNOWN_ORDER");
        try {
            var outcome = verification.verify(attemptId);              // Razorpay's API answer, not the payload
            return settled(eventId, stored.id(), Status.PROCESSED, "LOOKUP_" + outcome.name());
        } catch (RuntimeException e) {
            events.mark(stored.id(), Status.FAILED, e.getClass().getSimpleName());   // 5xx → Razorpay retries → reclaimed
            throw e;
        }
    }

    /** payment.* and refund.* events carry the payment entity; order.paid carries the order entity too. */
    private static String orderId(JsonNode root) {
        String fromPayment = text(root.path("payload").path("payment").path("entity"), "order_id");
        if (fromPayment != null) return fromPayment;
        return text(root.path("payload").path("order").path("entity"), "id");
    }

    private static String text(JsonNode node, String field) {
        var v = node.path(field);
        if (!v.isString()) return null;
        String s = v.asString();
        return s.isBlank() || s.length() > 64 ? null : s;
    }

    private WebhookInbox.Outcome refuse(String reason, String hash, WebhookInbox.Outcome outcome) {
        rejections.record(PROVIDER, reason, hash, clock.instant());
        log.info("razorpay webhook refused reason={}", reason);
        return outcome;
    }

    private WebhookInbox.Outcome settled(String eventId, UUID id, Status status, String note) {
        events.mark(id, status, note);
        log.info("razorpay webhook event={} status={} note={}", eventId, status, note);
        return WebhookInbox.Outcome.ACCEPTED;
    }
}
