package com.payshield.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.PayShieldException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Screen 3: the customer sees a plain-language story of their own top-up, and never internal or contradicted-evidence codes. */
class CustomerTimelineIT extends IntegrationTestBase {
    @Autowired CustomerTimeline timeline; @Autowired AuditLog audit; @Autowired JdbcClient jdbc; @Autowired TransactionTemplate tx;
    Fixtures fx; UUID customer, intent, attempt, caseId;

    @BeforeEach void setUp() {
        fx = new Fixtures(jdbc);
        customer = fx.customer("CUSTOMER"); var w = fx.wallet(customer, 0); intent = fx.intent(customer, w, 50_000, "PAYING");
        attempt = fx.attempt(intent, w, 50_000, "PENDING", "NOT_CREDITED");
        caseId = UUID.randomUUID();
        jdbc.sql("insert into reconciliation_cases(id,attempt_id,reason,status,next_check_at) values (?,?,'CONFIRMATION_OVERDUE','OPEN',?)")
            .params(caseId, attempt, Timestamp.from(clock.instant())).update();
    }

    void log(String type, UUID id, String action) {
        tx.executeWithoutResult(s -> audit.record(type, id, Actor.SYSTEM, action, Map.of()));
        clock.advance(java.time.Duration.ofSeconds(1));
    }

    List<String> texts() { return timeline.forIntent(customer, intent).stream().map(CustomerTimeline.Entry::text).toList(); }

    @Test void mapsTheJourneyInOrderCollapsesRepeatsAndHidesInternalCodes() {
        log("topup_intent", intent, "INTENT_CREATED");
        log("topup_intent", intent, "RISK_ASSESSED");
        log("topup_intent", intent, "RISK_ASSESSED");                  // a recheck: shown once
        log("payment_attempt", attempt, "ATTEMPT_CREATED");
        log("payment_attempt", attempt, "INITIATION_ACCEPTED");
        log("payment_attempt", attempt, "STALE_STATUS_IGNORED");       // internal: hidden
        log("reconciliation_case", caseId, "CASE_OPENED");
        log("reconciliation_case", caseId, "ADMIN_RECHECK_QUEUED");    // internal: hidden
        log("payment_attempt", attempt, "PROVIDER_STATUS_SUCCEEDED");
        log("payment_attempt", attempt, "WALLET_CREDITED");
        assertThat(texts()).containsExactly("Top-up created", "Payment health checked", "Payment started",
            "Payment request accepted by the provider", "Status check with the provider started", "Provider confirmed the payment",
            "Wallet credited");
        var credited = timeline.forIntent(customer, intent).getLast();
        assertThat(credited.tone()).isEqualTo("success");
        assertThat(credited.icon()).startsWith("bi-");
    }

    @Test void contradictedEvidenceReadsAsAnEscalationNeverAsItsCode() {
        log("payment_attempt", attempt, "PROVIDER_STATUS_SUCCEEDED");
        log("payment_attempt", attempt, "PROVIDER_STATUS_CONFLICT");
        log("payment_attempt", attempt, "PROVIDER_DATA_MISMATCH");
        log("reconciliation_case", caseId, "CASE_ESCALATED");
        assertThat(texts()).containsExactly("Provider confirmed the payment", "Escalated to our support team");
        assertThat(texts()).noneMatch(t -> t.contains("CONFLICT") || t.contains("MISMATCH") || t.contains("_"));
    }

    /** A case opened on contradicted evidence is not a status check the customer is waiting on: the escalation says it all. */
    @Test void aCaseOpenedForAConflictIsNotPresentedAsAStatusCheck() {
        log("payment_attempt", attempt, "PROVIDER_DATA_MISMATCH");
        tx.executeWithoutResult(s -> audit.record("reconciliation_case", caseId, Actor.SYSTEM, "CASE_OPENED", Map.of("reason", "PROVIDER_DATA_CONFLICT")));
        assertThat(texts()).containsExactly("Escalated to our support team");
    }

    @Test void anotherIntentsEventsNeverLeakIn() {
        var otherIntent = fx.intent(customer, fx.wallet(fx.customer("CUSTOMER"), 0), 10_000, "OPEN");
        log("topup_intent", otherIntent, "INTENT_CREATED");
        log("topup_intent", intent, "INTENT_CREATED");
        assertThat(texts()).containsExactly("Top-up created");
    }

    @Test void anotherCustomerGetsNotFound() {
        assertThatThrownBy(() -> timeline.forIntent(fx.customer("CUSTOMER"), intent)).isInstanceOf(PayShieldException.class);
    }
}
