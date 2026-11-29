package com.payshield.webhook;

import com.payshield.payment.IdempotencyKeys;
import com.payshield.payment.PaymentAttemptRepository;
import com.payshield.payment.PaymentSettlement;
import com.payshield.payment.provider.ProviderPaymentSnapshot;
import com.payshield.payment.provider.RecoveryEvidence;
import com.payshield.payment.provider.SimUpiPaymentProvider;
import com.payshield.payment.state.TransitionResult;
import com.payshield.webhook.ProviderEventStore.Status;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * authenticate the exact bytes → parse → persist (dedupe) → claim → settle → mark. Nothing is parsed before the signature
 * holds, nothing is processed before it is stored, and processing goes through the same {@link PaymentSettlement} as a
 * provider lookup, so monotonic state and exactly-once credit apply to webhooks unchanged. Runs outside any transaction.
 */
@Service
public class WebhookInbox {
    public enum Outcome { ACCEPTED, DUPLICATE, UNAUTHENTICATED, MALFORMED, UNKNOWN_PROVIDER }
    static final String PROVIDER = "simupi";
    /** Longer than any settle (two short transactions); a claim older than this belongs to a crashed request. */
    static final Duration CLAIM = Duration.ofSeconds(30);
    private static final Logger log = LoggerFactory.getLogger(WebhookInbox.class);

    private final WebhookSignatureVerifier verifier; private final ProviderEventStore events; private final WebhookRejections rejections;
    private final PaymentAttemptRepository attempts; private final PaymentSettlement settlement; private final JsonMapper json;
    private final Clock clock; private final MeterRegistry meters;

    WebhookInbox(WebhookSignatureVerifier verifier, ProviderEventStore events, WebhookRejections rejections, PaymentAttemptRepository attempts,
                 PaymentSettlement settlement, JsonMapper json, Clock clock, MeterRegistry meters) {
        this.verifier = verifier; this.events = events; this.rejections = rejections; this.attempts = attempts;
        this.settlement = settlement; this.json = json; this.clock = clock; this.meters = meters;
    }

    public static boolean knows(String provider) { return PROVIDER.equals(provider); }

    /** {@code payshield.webhook.received{outcome}}: a rising UNAUTHENTICATED rate is a misconfigured secret or an attack. */
    public Outcome receive(String provider, String signature, byte[] rawBody) {
        var outcome = process(provider, signature, rawBody);
        meters.counter("payshield.webhook.received", "outcome", outcome.name()).increment();
        return outcome;
    }

    private Outcome process(String provider, String signature, byte[] rawBody) {
        if (!knows(provider)) return Outcome.UNKNOWN_PROVIDER;
        var now = clock.instant();
        String hash = IdempotencyKeys.sha256Bytes(rawBody);
        var verdict = verifier.verify(signature, rawBody, now);
        if (verdict != WebhookSignatureVerifier.Result.VALID) return refuse(provider, verdict.name(), hash, Outcome.UNAUTHENTICATED);

        ProviderWebhook evt;
        try { evt = json.readValue(rawBody, ProviderWebhook.class); }
        catch (JacksonException e) { return refuse(provider, "MALFORMED", hash, Outcome.MALFORMED); }   // never log parser text: it quotes input
        if (evt == null || !evt.wellFormed()) return refuse(provider, "MALFORMED", hash, Outcome.MALFORMED);

        UUID attemptId = parseUuid(evt.data().merchantReference()).filter(attempts::existsById).orElse(null);
        var stored = events.upsert(provider, evt, attemptId, hash, now);
        if (!stored.inserted() && !stored.payloadHash().equals(hash)) {
            log.warn("webhook event={} reused with a different payload; not applied", evt.eventId());
            return refuse(provider, "EVENT_ID_REUSED", hash, Outcome.DUPLICATE);    // 2xx: a provider retry cannot fix it
        }
        if (!events.claim(stored.id(), now, now.plus(CLAIM))) return logged(evt, Outcome.DUPLICATE);   // settled, or in flight

        if (attemptId == null) return settled(evt, stored.id(), Status.QUARANTINED, "UNKNOWN_MERCHANT_REFERENCE");
        var recovery = recovery(evt.data().recovery());
        if (recovery.isEmpty()) return settled(evt, stored.id(), Status.QUARANTINED, "UNKNOWN_RECOVERY");
        try {
            var d = evt.data();
            var r = settlement.settle(attemptId, new ProviderPaymentSnapshot(d.providerReference(), d.merchantReference(), d.amountPaise(),
                d.currency(), SimUpiPaymentProvider.mapStatus(d.status()), recovery.get()), "WEBHOOK");
            if (r.quarantined()) return settled(evt, stored.id(), Status.QUARANTINED, "PROVIDER_DATA_MISMATCH");
            var status = r.transition() == TransitionResult.REJECTED_REGRESSION ? Status.IGNORED : Status.PROCESSED;
            return settled(evt, stored.id(), status, r.transition().name());
        } catch (RuntimeException e) {
            events.mark(stored.id(), Status.FAILED, e.getClass().getSimpleName());   // 5xx → the provider retries → reclaimed
            throw e;
        }
    }

    private Outcome refuse(String provider, String reason, String hash, Outcome outcome) {
        rejections.record(provider, reason, hash, clock.instant());
        log.info("webhook refused reason={}", reason);
        return outcome;
    }

    private Outcome settled(ProviderWebhook evt, UUID id, Status status, String note) {
        events.mark(id, status, note);
        log.info("webhook event={} status={} note={}", evt.eventId(), status, note);
        return Outcome.ACCEPTED;
    }

    private static Outcome logged(ProviderWebhook evt, Outcome outcome) {
        log.info("webhook event={} outcome={}", evt.eventId(), outcome);
        return outcome;
    }

    private static Optional<RecoveryEvidence> recovery(String s) {
        return Arrays.stream(RecoveryEvidence.values()).filter(r -> r.name().equals(s)).findFirst();
    }

    private static Optional<UUID> parseUuid(String s) {
        try { return Optional.of(UUID.fromString(s)); } catch (IllegalArgumentException e) { return Optional.empty(); }
    }
}
