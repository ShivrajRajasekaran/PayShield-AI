package com.payshield.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.payment.PaymentVerificationService.Outcome;
import com.payshield.payment.provider.InitiationResult;
import com.payshield.payment.provider.ProviderPaymentSnapshot;
import com.payshield.payment.provider.RecoveryEvidence;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.support.TestUsers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/** Money-path edge cases: escalation as a hard stop, claimed re-sends, synchronous success, crash recovery. */
@ExtendWith(OutputCaptureExtension.class)
@Timeout(60)
class PaymentSafetyIT extends PaymentApiTestSupport {
    @Autowired PaymentSettlement settlement; @Autowired PaymentStateService state; @Autowired PaymentVerificationService verification;
    @Autowired TransactionTemplate tx;

    @AfterEach void noProviderCallRanInsideATransaction(CapturedOutput out) {
        assertThat(out.getAll()).doesNotContain("IllegalStateException").doesNotContain("must not run inside a transaction");
    }

    ProviderPaymentSnapshot snapshot(String attempt, String ref, ProviderStatus status) {
        return new ProviderPaymentSnapshot(ref, attempt, 50_000, "INR", status, RecoveryEvidence.NONE);
    }

    String view(String intentId) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.get("/api/v1/topups/{id}", intentId).with(user(TestUsers.customer(customer))))
            .andReturn().getResponse().getContentAsString();
    }

    /** Week 1 escalations are contradicted evidence: nothing moves money automatically, and checks stop asking the provider. */
    @Test void escalationIsAHardStopForMoneyMovement() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);
        String ref = attemptColumn(attempt, "provider_reference");
        stubLookup(attempt, "SUCCEEDED", 60_000);
        statusCheck(intent).andExpect(jsonPath("$.view").value("UNDER_REVIEW"));
        int auditRows = audits(attempt);

        stubLookup(attempt, ref, "SUCCEEDED", 50_000);                  // a later, consistent answer ...
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("UNDER_REVIEW"));
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(jsonPath("$.view").value("UNDER_REVIEW"));
        PROVIDER.verify(1, getRequestedFor(urlEqualTo("/sim/v1/payments/" + attempt)));    // ... is never even fetched
        assertThat(audits(attempt)).as("no audit noise per click").isEqualTo(auditRows);

        settlement.settle(UUID.fromString(attempt), snapshot(attempt, ref, ProviderStatus.SUCCEEDED), "WEBHOOK");
        assertThat(attemptColumn(attempt, "provider_status")).isEqualTo("SUCCEEDED");         // evidence is recorded ...
        assertThat(attemptColumn(attempt, "wallet_status")).isEqualTo("NOT_CREDITED");       // ... but not acted on
        assertThat(fx.balance(wallet)).isZero();
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isZero();
        assertThat(view(intent)).contains("\"view\":\"UNDER_REVIEW\"");
    }

    @Test void synchronousSuccessAtPayIsCreditedImmediately() throws Exception {
        stubAccepted("SUCCEEDED");
        String intent = createIntent(50_000);
        pay(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("COMPLETED")).andExpect(jsonPath("$.status").value("CLOSED"));
        String attempt = attemptId(intent);
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        PROVIDER.verify(0, getRequestedFor(urlPathMatching("/sim/v1/payments/.*")));
    }

    @Test void reinitiationAnsweredSucceededIsCredited() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);
        PROVIDER.stubFor(get("/sim/v1/payments/" + attempt).willReturn(notFound()));
        stubAccepted("SUCCEEDED");
        clock.advance(Duration.ofSeconds(11));
        statusCheck(intent).andExpect(jsonPath("$.view").value("COMPLETED"));
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        PROVIDER.verify(2, postRequestedFor(urlEqualTo("/sim/v1/payments")).withHeader("Idempotency-Key", equalTo("ps-" + attempt)));
    }

    /** A lookup showing the provider holds the payment (PENDING) closes the reconciliation an indeterminate initiation opened. */
    @Test void pendingLookupAfterIndeterminateInitiationClosesTheReconciliation() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("RECONCILIATION_PENDING");
        stubLookup(attempt, "SIM-PEND0001", "PENDING", 50_000);
        statusCheck(intent).andExpect(jsonPath("$.view").value("PENDING"));
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("NONE");
        assertThat(attemptColumn(attempt, "provider_reference")).isEqualTo("SIM-PEND0001");
    }

    /** The process died after the pay transaction committed: the attempt was never sent and has no next_check_at. */
    @Test void attemptOrphanedByACrashIsSentAfterTheGrace() throws Exception {
        UUID intent = fx.intent(customer, wallet, 50_000, "PAYING");
        String attempt = fx.notStartedAttempt(intent, wallet, 50_000, clock.instant().minusSeconds(15)).toString();
        PROVIDER.stubFor(get("/sim/v1/payments/" + attempt).willReturn(notFound()));
        stubAccepted("PENDING");
        statusCheck(intent.toString()).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("PENDING"));
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/sim/v1/payments")).withHeader("Idempotency-Key", equalTo("ps-" + attempt)));
        assertThat(attemptColumn(attempt, "initiation_outcome")).isEqualTo("ACCEPTED");
        assertThat(attemptColumn(attempt, "provider_reference")).startsWith("SIM-");
    }

    /** Two verifications racing past the per-intent cooldown (e.g. customer + reconciliation): the lease admits ONE re-send. */
    @Test void overlappingVerificationsResendOnce() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));
        String intent = createIntent(50_000);
        pay(intent);
        UUID attempt = UUID.fromString(attemptId(intent));
        PROVIDER.stubFor(get("/sim/v1/payments/" + attempt).willReturn(notFound()));
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withFixedDelay(1_000)
            .withHeader("Content-Type", "application/json").withTransformers("response-template")
            .withBody("{\"providerReference\":\"SIM-SLOW0001\",\"merchantReference\":\"{{jsonPath request.body '$.merchantReference'}}\",\"amountPaise\":{{jsonPath request.body '$.amountPaise'}},\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}")));
        clock.advance(Duration.ofSeconds(11));
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1);
        List<Future<Outcome>> outcomes = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 2; i++) outcomes.add(pool.submit(() -> { ready.countDown(); start.await(); return verification.verify(attempt); }));
            ready.await();
            start.countDown();
        }
        List<Outcome> results = new ArrayList<>();
        for (var f : outcomes) results.add(f.get());
        assertThat(results).containsExactlyInAnyOrder(Outcome.REINITIATED, Outcome.NO_CHANGE);
        PROVIDER.verify(2, postRequestedFor(urlEqualTo("/sim/v1/payments")));       // the original + exactly one re-send
        assertThat(attemptColumn(attempt.toString(), "provider_status")).isEqualTo("PENDING");
    }

    /** FAILED was verified (intent freed), then a late "accepted" arrives: money may be held — escalate and block the intent. */
    @Test void lateAcceptedAfterFailedEscalatesAndBlocksTheIntent() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);
        UUID id = UUID.fromString(attempt);
        settlement.settle(id, snapshot(attempt, "SIM-FAIL0001", ProviderStatus.FAILED), "LOOKUP");
        assertThat(view(intent)).contains("\"canPay\":true");

        assertThat(state.recordInitiation(id, new InitiationResult.Accepted("SIM-FAIL0001", ProviderStatus.PENDING))).isFalse();
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("ESCALATED");
        assertThat(attemptColumn(attempt, "provider_status")).isEqualTo("FAILED");
        assertThat(attemptColumn(attempt, "initiation_outcome")).isEqualTo("INDETERMINATE");
        assertThat(audits(attempt, "INITIATION_ACCEPTED_AFTER_FAILED")).isEqualTo(1);
        assertThat(attemptColumn(attempt, "next_check_at")).as("escalated attempt stays visible to the due-sweep").isNotNull();
        assertThat(view(intent)).contains("\"view\":\"UNDER_REVIEW\"").contains("\"canPay\":false");
        stubAccepted("PENDING");
        pay(intent).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INTENT_NOT_PAYABLE"));
        assertThat(attempts(intent)).isEqualTo(1);
    }

    /** A terminal conflict (FAILED, then SUCCEEDED reported) escalates; FAILED had cleared next_check_at, so it is re-set. */
    @Test void terminalConflictEscalatesAndStaysDue() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(400)));
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("FAILED"));
        String attempt = attemptId(intent);
        assertThat(attemptColumn(attempt, "next_check_at")).isNull();
        settlement.settle(UUID.fromString(attempt), snapshot(attempt, "SIM-CONF0001", ProviderStatus.SUCCEEDED), "WEBHOOK");
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("ESCALATED");
        assertThat(attemptColumn(attempt, "next_check_at")).isNotNull();
        assertThat(audits(attempt, "PROVIDER_STATUS_CONFLICT")).isEqualTo(1);
        assertThat(fx.balance(wallet)).isZero();
    }

    /** A webhook handler must not wrap settlement in its own transaction: the credit must commit separately. */
    @Test void settlementRefusesToRunInsideATransaction() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        UUID id = UUID.fromString(attemptId(intent));
        var snap = snapshot(id.toString(), attemptColumn(id.toString(), "provider_reference"), ProviderStatus.SUCCEEDED);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> settlement.settle(id, snap, "WEBHOOK"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> settlement.creditSafely(id))).isInstanceOf(IllegalStateException.class);
        assertThat(attemptColumn(id.toString(), "provider_status")).isEqualTo("PENDING");
        assertThat(fx.balance(wallet)).isZero();
    }
}
