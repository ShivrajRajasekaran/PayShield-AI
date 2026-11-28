package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.payment.provider.ProviderPaymentSnapshot;
import com.payshield.payment.provider.RecoveryEvidence;
import com.payshield.payment.state.ProviderStatus;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Interim rule until reconciliation handles it (Task 3.4): provider evidence that money went back (reversal/refund) is
 * recorded, escalates the attempt and never moves money automatically.
 */
class PaymentRecoveryEvidenceIT extends PaymentApiTestSupport {
    @Autowired PaymentSettlement settlement;

    @Test void lookupSucceededButReversedIsNotCredited() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("PENDING"));
        String attempt = attemptId(intent);
        stubLookup(attempt, attemptColumn(attempt, "provider_reference"), "SUCCEEDED", 50_000, "REVERSED");

        statusCheck(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("UNDER_REVIEW"));

        assertThat(attemptColumn(attempt, "provider_status")).isEqualTo("SUCCEEDED");
        assertThat(attemptColumn(attempt, "wallet_status")).isEqualTo("NOT_CREDITED");
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("ESCALATED");
        assertThat(attemptColumn(attempt, "next_check_at")).as("stays visible to the due-sweep").isNotNull();
        assertThat(fx.balance(wallet)).isZero();
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isZero();
        assertThat(recoveryAudit(attempt)).isEqualTo("{\"source\": \"LOOKUP\", \"recovery\": \"REVERSED\"}");
    }

    @Test void settledSucceededButRefundedIsNotCredited() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);

        var result = settlement.settle(UUID.fromString(attempt), snapshot(attempt, RecoveryEvidence.REFUNDED), "WEBHOOK");
        var duplicate = settlement.settle(UUID.fromString(attempt), snapshot(attempt, RecoveryEvidence.REFUNDED), "WEBHOOK");

        assertThat(result.creditDue()).isFalse();
        assertThat(duplicate.creditDue()).isFalse();
        assertThat(attemptColumn(attempt, "wallet_status")).isEqualTo("NOT_CREDITED");
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("ESCALATED");
        assertThat(fx.balance(wallet)).isZero();
        assertThat(audits(attempt, "PROVIDER_RECOVERY_UNHANDLED")).as("a duplicate delivery is not re-audited").isEqualTo(1);
    }

    /** Escalating BEFORE the FAILED status is applied keeps the intent blocked: the provider may still be returning money. */
    @Test void lookupFailedWithRefundPendingKeepsTheIntentBlocked() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);
        stubLookup(attempt, attemptColumn(attempt, "provider_reference"), "FAILED", 50_000, "REFUND_PENDING");

        statusCheck(intent).andExpect(status().isOk())
            .andExpect(jsonPath("$.view").value("UNDER_REVIEW")).andExpect(jsonPath("$.canPay").value(false));

        assertThat(attemptColumn(attempt, "provider_status")).isEqualTo("FAILED");
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("ESCALATED");
        assertThat(attemptColumn(attempt, "next_check_at")).isNotNull();
        assertThat(jdbc.sql("select status from topup_intents where id = ?::uuid").param(intent).query(String.class).single()).isEqualTo("PAYING");
        assertThat(attempts(intent)).isEqualTo(1);
        assertThat(audits(attempt, "PROVIDER_RECOVERY_UNHANDLED")).isEqualTo(1);
    }

    /** The compensating wallet reversal arrives with reconciliation (Week 3); until then a person must look at it. */
    @Test void reversalEvidenceForACreditedAttemptEscalatesWithoutTouchingTheBalance() throws Exception {
        stubAccepted("SUCCEEDED");
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("COMPLETED"));
        String attempt = attemptId(intent);
        assertThat(fx.balance(wallet)).isEqualTo(50_000);

        var result = settlement.settle(UUID.fromString(attempt), snapshot(attempt, RecoveryEvidence.REVERSED), "WEBHOOK");

        assertThat(result.creditDue()).isFalse();
        assertThat(attemptColumn(attempt, "wallet_status")).isEqualTo("CREDITED");
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("ESCALATED");
        assertThat(attemptColumn(attempt, "next_check_at")).isNotNull();
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        assertThat(recoveryAudit(attempt)).isEqualTo("{\"source\": \"WEBHOOK\", \"recovery\": \"REVERSED\"}");
    }

    private ProviderPaymentSnapshot snapshot(String attempt, RecoveryEvidence recovery) {
        return new ProviderPaymentSnapshot(attemptColumn(attempt, "provider_reference"), attempt, 50_000, "INR", ProviderStatus.SUCCEEDED, recovery);
    }

    private String recoveryAudit(String attempt) {
        return jdbc.sql("select details_json::text from audit_events where entity_id = ?::uuid and action = 'PROVIDER_RECOVERY_UNHANDLED'")
            .param(attempt).query(String.class).single();
    }
}
