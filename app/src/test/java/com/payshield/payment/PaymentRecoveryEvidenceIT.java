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
 * §17 "Verified refund or reversal → correct recovery state; no unbacked wallet credit" (Task 3.4). Verified provider
 * evidence that money went back is recorded as the matching recovery state; a credited wallet gets exactly one
 * compensating REVERSAL entry in the same transaction; an uncredited one is never credited. "Refunded"/"Reversed" is only
 * ever shown from that evidence (CLAUDE.md invariant 4).
 */
class PaymentRecoveryEvidenceIT extends PaymentApiTestSupport {
    @Autowired PaymentSettlement settlement;

    String paidPending() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("PENDING"));
        return intent;
    }
    String paidCredited() throws Exception {
        stubAccepted("SUCCEEDED");
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("COMPLETED"));
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        return intent;
    }
    PaymentStateService.ApplyResult settle(String attempt, ProviderStatus status, RecoveryEvidence r) {
        return settlement.settle(UUID.fromString(attempt), new ProviderPaymentSnapshot(attemptColumn(attempt, "provider_reference"), attempt,
                                                                                       50_000, "INR", status, r), "WEBHOOK");
    }
    String facts(String attempt) {
        return attemptColumn(attempt, "provider_status") + "/" + attemptColumn(attempt, "wallet_status") + "/" + attemptColumn(attempt, "recovery_status");
    }
    int reversals(String attempt) { return fx.entries(UUID.fromString(attempt), "REVERSAL"); }
    String view(String intent) throws Exception {
        return com.jayway.jsonpath.JsonPath.read(statusOrGet(intent), "$.view");
    }
    String statusOrGet(String intent) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/topups/{id}", intent)
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(
                    com.payshield.support.TestUsers.customer(customer))))
            .andReturn().getResponse().getContentAsString();
    }

    // ---------------------------------------------------------------------------------------- before any credit

    @Test void aLookupReportingSuccessAndReversalNeverCreditsAndShowsReversed() throws Exception {
        String intent = paidPending(), attempt = attemptId(intent);
        stubLookup(attempt, attemptColumn(attempt, "provider_reference"), "SUCCEEDED", 50_000, "REVERSED");

        statusCheck(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("REVERSED")).andExpect(jsonPath("$.canPay").value(false));

        assertThat(facts(attempt)).isEqualTo("SUCCEEDED/NOT_CREDITED/REVERSED");
        assertThat(fx.balance(wallet)).isZero();
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isZero();
        assertThat(reversals(attempt)).isZero();                                  // nothing to compensate
        assertThat(audits(attempt, "RECOVERY_REVERSED")).isEqualTo(1);
    }

    @Test void aRefundOfAnUncreditedPaymentIsRefundedAndDuplicatesAreHarmless() throws Exception {
        String intent = paidPending(), attempt = attemptId(intent);
        var first = settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REFUNDED);
        var duplicate = settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REFUNDED);
        assertThat(first.creditDue()).isFalse();
        assertThat(duplicate.creditDue()).isFalse();
        assertThat(facts(attempt)).isEqualTo("SUCCEEDED/NOT_CREDITED/REFUNDED");
        assertThat(fx.balance(wallet)).isZero();
        assertThat(audits(attempt, "RECOVERY_REFUNDED")).as("a duplicate is not re-audited").isEqualTo(1);
        assertThat(view(intent)).isEqualTo("REFUNDED");
    }

    /** A refund still under way may yet return money: the top-up stays blocked so nobody pays twice meanwhile. */
    @Test void aFailedPaymentWithARefundPendingKeepsTheTopupBlocked() throws Exception {
        String intent = paidPending(), attempt = attemptId(intent);
        stubLookup(attempt, attemptColumn(attempt, "provider_reference"), "FAILED", 50_000, "REFUND_PENDING");

        statusCheck(intent).andExpect(status().isOk())
            .andExpect(jsonPath("$.view").value("REFUND_PENDING")).andExpect(jsonPath("$.canPay").value(false));

        assertThat(facts(attempt)).isEqualTo("FAILED/NOT_CREDITED/REFUND_PENDING");
        assertThat(jdbc.sql("select status from topup_intents where id = ?::uuid").param(intent).query(String.class).single()).isEqualTo("PAYING");
        assertThat(attemptColumn(attempt, "next_check_at")).as("polled until the refund is confirmed").isNotNull();
    }

    // ----------------------------------------------------------------------------------------- after a credit

    @Test void aReversalOfACreditedPaymentPostsOneCompensatingEntry() throws Exception {
        String intent = paidCredited(), attempt = attemptId(intent);
        settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REVERSED);
        settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REVERSED);   // duplicate evidence
        assertThat(reversals(attempt)).isEqualTo(1);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);  // the ledger keeps both facts
        assertThat(fx.balance(wallet)).isZero();
        assertThat(facts(attempt)).isEqualTo("SUCCEEDED/REVERSED/REVERSED");
        assertThat(jdbc.sql("select balance_after_paise from wallet_entries where attempt_id = ?::uuid and entry_type = 'REVERSAL'")
            .param(attempt).query(Long.class).single()).isZero();
        assertThat(view(intent)).isEqualTo("REVERSED");
    }

    @Test void refundPendingIsNotRefundedUntilTheProviderConfirmsIt() throws Exception {
        String intent = paidCredited(), attempt = attemptId(intent);
        settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REFUND_PENDING);
        assertThat(facts(attempt)).isEqualTo("SUCCEEDED/CREDITED/REFUND_PENDING");
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(view(intent)).isEqualTo("REFUND_PENDING");

        settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REFUNDED);
        assertThat(facts(attempt)).isEqualTo("SUCCEEDED/REVERSED/REFUNDED");
        assertThat(fx.balance(wallet)).isZero();
        assertThat(reversals(attempt)).isEqualTo(1);
        assertThat(view(intent)).isEqualTo("REFUNDED");
    }

    @Test void staleRefundPendingAfterRefundedIsIgnored() throws Exception {
        String intent = paidCredited(), attempt = attemptId(intent);
        settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REFUNDED);
        settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REFUND_PENDING);   // out of order
        assertThat(facts(attempt)).isEqualTo("SUCCEEDED/REVERSED/REFUNDED");
        assertThat(audits(attempt, "STALE_RECOVERY_IGNORED")).isEqualTo(1);
    }

    /** The money was already spent in the wallet: never a negative balance; a person decides. */
    @Test void aReversalExceedingTheBalanceEscalatesWithoutTouchingTheLedger() throws Exception {
        String intent = paidCredited(), attempt = attemptId(intent);
        jdbc.sql("update wallets set balance_paise = 10000 where id = ?").param(wallet).update();
        settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REVERSED);
        assertThat(reversals(attempt)).isZero();
        assertThat(fx.balance(wallet)).isEqualTo(10_000);
        assertThat(facts(attempt)).isEqualTo("SUCCEEDED/CREDITED/ESCALATED");
        assertThat(audits(attempt, "REVERSAL_EXCEEDS_BALANCE")).isEqualTo(1);
        assertThat(attemptColumn(attempt, "next_check_at")).as("visible to the case opener").isNotNull();
        assertThat(view(intent)).isEqualTo("UNDER_REVIEW");
    }

    /** Escalation is a hard stop for automatic money movement, in both directions. */
    @Test void evidenceForAnEscalatedAttemptMovesNoMoney() throws Exception {
        String intent = paidCredited(), attempt = attemptId(intent);
        jdbc.sql("update payment_attempts set recovery_status = 'ESCALATED' where id = ?::uuid").param(attempt).update();
        settle(attempt, ProviderStatus.SUCCEEDED, RecoveryEvidence.REVERSED);
        assertThat(facts(attempt)).isEqualTo("SUCCEEDED/CREDITED/ESCALATED");
        assertThat(reversals(attempt)).isZero();
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(audits(attempt, "RECOVERY_EVIDENCE_WHILE_ESCALATED")).isEqualTo(1);
    }
}
