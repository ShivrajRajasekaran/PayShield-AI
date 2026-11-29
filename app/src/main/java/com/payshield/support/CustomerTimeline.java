package com.payshield.support;

import com.payshield.common.error.PayShieldException;
import com.payshield.payment.TopupIntentRepository;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Screen 3's timeline: the audit trail of one top-up (the intent, its attempts and their reconciliation cases) translated
 * into customer copy. Allow-list: an action without an entry here is never shown. Contradicted provider evidence reads as
 * an escalation (true, and no internal code leaks); consecutive repeats (e.g. health rechecks) collapse into the latest.
 */
@Service
public class CustomerTimeline {
    public record Entry(Instant at, String text, String tone, String icon) {}
    private record Copy(String text, String tone, String icon) {}

    private static final Copy ESCALATED = new Copy("Escalated to our support team", "warning", "bi-life-preserver");
    private static final Map<String, Copy> COPY = Map.ofEntries(
        Map.entry("INTENT_CREATED", new Copy("Top-up created", "neutral", "bi-plus-circle")),
        Map.entry("RISK_ASSESSED", new Copy("Payment health checked", "neutral", "bi-activity")),
        Map.entry("RISK_ACKNOWLEDGED", new Copy("You chose to continue despite the warning", "warning", "bi-exclamation-triangle")),
        Map.entry("ATTEMPT_CREATED", new Copy("Payment started", "pending", "bi-send")),
        Map.entry("INITIATION_ACCEPTED", new Copy("Payment request accepted by the provider", "pending", "bi-check2")),
        Map.entry("INITIATION_INDETERMINATE", new Copy("No response from the provider yet. We're verifying", "pending", "bi-hourglass-split")),
        Map.entry("INITIATION_REJECTED", new Copy("The provider declined the payment request", "danger", "bi-x-circle")),
        Map.entry("PROVIDER_STATUS_PENDING", new Copy("Provider reports the payment is pending", "pending", "bi-hourglass")),
        Map.entry("PROVIDER_STATUS_SUCCEEDED", new Copy("Provider confirmed the payment", "success", "bi-patch-check")),
        Map.entry("PROVIDER_STATUS_FAILED", new Copy("Provider reported the payment failed", "danger", "bi-x-circle")),
        Map.entry("WALLET_CREDITED", new Copy("Wallet credited", "success", "bi-wallet2")),
        Map.entry("WALLET_CREDIT_FAILED", new Copy("Wallet credit delayed; retrying automatically", "warning", "bi-arrow-repeat")),
        Map.entry("CASE_OPENED", new Copy("Status check with the provider started", "pending", "bi-search")),
        Map.entry("PROVIDER_RECOVERY_UNHANDLED", new Copy("The provider reported a change to this payment; our team is reviewing it", "warning", "bi-life-preserver")),
        Map.entry("INTENT_EXPIRED", new Copy("Top-up expired", "neutral", "bi-clock")),
        // Task 3.4: only ever written from verified provider evidence
        Map.entry("RECOVERY_REFUND_PENDING", new Copy("Refund requested; awaiting provider confirmation", "warning", "bi-hourglass")),
        Map.entry("RECOVERY_REFUNDED", new Copy("Refund confirmed by the provider", "neutral", "bi-arrow-counterclockwise")),
        Map.entry("RECOVERY_REVERSED", new Copy("Reversal confirmed by the provider", "neutral", "bi-arrow-counterclockwise")),
        Map.entry("WALLET_REVERSED", new Copy("Wallet credit reversed", "neutral", "bi-wallet2")),
        Map.entry("REVERSAL_EXCEEDS_BALANCE", ESCALATED),
        Map.entry("CASE_ESCALATED", ESCALATED), Map.entry("ADMIN_ESCALATED", ESCALATED),
        Map.entry("PROVIDER_STATUS_CONFLICT", ESCALATED), Map.entry("PROVIDER_DATA_MISMATCH", ESCALATED),
        Map.entry("PROVIDER_REFERENCE_CONFLICT", ESCALATED), Map.entry("INITIATION_REJECTED_CONFLICT", ESCALATED),
        Map.entry("INITIATION_ACCEPTED_AFTER_FAILED", ESCALATED));

    private final TopupIntentRepository intents; private final JdbcClient jdbc;
    CustomerTimeline(TopupIntentRepository intents, JdbcClient jdbc) { this.intents = intents; this.jdbc = jdbc; }

    /** @throws PayShieldException NOT_FOUND for an unknown or foreign intent (same as every customer route) */
    public List<Entry> forIntent(UUID customerId, UUID intentId) {
        intents.findByIdAndCustomerId(intentId, customerId).orElseThrow(PayShieldException::notFound);
        var rows = jdbc.sql("""
            select action, occurred_at, details_json->>'reason' from audit_events
             where (entity_type = 'topup_intent' and entity_id = :intent)
                or (entity_type = 'payment_attempt' and entity_id in (select id from payment_attempts where intent_id = :intent))
                or (entity_type = 'reconciliation_case' and entity_id in
                       (select c.id from reconciliation_cases c join payment_attempts a on a.id = c.attempt_id where a.intent_id = :intent))
             order by id""")
            .param("intent", intentId)
            .query((rs, i) -> new Object[] {rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant(), rs.getString(3)}).list();
        var out = new ArrayList<Entry>();
        for (var row : rows) {
            var copy = COPY.get((String) row[0]);
            if (copy == null) continue;
            // a conflict case is never polled: "status check started" would promise a check that will not happen
            if ("CASE_OPENED".equals(row[0]) && "PROVIDER_DATA_CONFLICT".equals(row[2])) continue;
            var entry = new Entry((Instant) row[1], copy.text(), copy.tone(), copy.icon());
            if (!out.isEmpty() && out.getLast().text().equals(copy.text())) out.set(out.size() - 1, entry);
            else out.add(entry);
        }
        return out;
    }
}
