package com.payshield.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.payment.provider.ProviderPaymentSnapshot;
import com.payshield.payment.provider.RecoveryEvidence;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.support.TestUsers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

@ExtendWith(OutputCaptureExtension.class)
@Timeout(60)
class PaymentFlowIT extends PaymentApiTestSupport {
    @Autowired PaymentSettlement settlement;

    /** The adapter throws IllegalStateException when called inside a transaction; any such call would surface here. */
    @AfterEach void noProviderCallRanInsideATransaction(CapturedOutput out) {
        assertThat(out.getAll()).doesNotContain("IllegalStateException").doesNotContain("must not run inside a transaction");
    }

    @Test void normalTopUpCreditsExactlyOnce() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("PENDING")).andExpect(jsonPath("$.canPay").value(false));
        String attempt = attemptId(intent);
        stubLookup(attempt, "SUCCEEDED", 50_000);
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("COMPLETED"));
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(jsonPath("$.view").value("COMPLETED"));      // repeat is harmless
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/sim/v1/payments")).withHeader("Idempotency-Key", equalTo("ps-" + attempt)));
        PROVIDER.verify(1, getRequestedFor(urlEqualTo("/sim/v1/payments/" + attempt)));   // a resolved attempt needs no lookup
    }

    @Test void concurrentPayClicksInitiateOnce() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        var ready = new CountDownLatch(10); var start = new CountDownLatch(1);
        List<Future<MvcResult>> results = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) results.add(pool.submit(() -> { ready.countDown(); start.await(); return pay(intent).andReturn(); }));
            ready.await();
            start.countDown();
        }
        for (var r : results) assertThat(r.get().getResponse().getStatus()).isEqualTo(200);
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/sim/v1/payments")));
        assertThat(attempts(intent)).isEqualTo(1);
    }

    @Test void initiationTimeoutIsUnknownNotFailure() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withFixedDelay(5_000)));
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("VERIFYING"))
                   .andExpect(jsonPath("$.message").value("Payment status is being verified. Do not retry this top-up yet."))
                   .andExpect(jsonPath("$.canPay").value(false));
        String attempt = attemptId(intent);
        assertThat(attemptColumn(attempt, "provider_status")).isEqualTo("UNKNOWN");
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("RECONCILIATION_PENDING");
        assertThat(audits(attempt, "INITIATION_INDETERMINATE")).isEqualTo(1);
    }

    @Test void timeoutAfterAcceptanceIsSettledByLookupWithOneCredit() throws Exception {
        stubAccepted("PENDING");
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withFixedDelay(5_000)
            .withHeader("Content-Type", "application/json").withTransformers("response-template")
            .withBody("{\"providerReference\":\"SIM-LATE0001\",\"merchantReference\":\"{{jsonPath request.body '$.merchantReference'}}\",\"amountPaise\":{{jsonPath request.body '$.amountPaise'}},\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}")));
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("VERIFYING"));
        String attempt = attemptId(intent);
        assertThat(attemptColumn(attempt, "provider_status")).isEqualTo("UNKNOWN");
        stubLookup(attempt, "SIM-LATE0001", "SUCCEEDED", 50_000);
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(jsonPath("$.view").value("COMPLETED")).andExpect(jsonPath("$.attempt.recoveryStatus").value("NONE"));
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        assertThat(attemptColumn(attempt, "provider_reference")).isEqualTo("SIM-LATE0001");
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/sim/v1/payments")));
    }

    @Test void providerNotFoundAfterTimeoutReinitiatesWithSameKey() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("VERIFYING"));
        String attempt = attemptId(intent);
        PROVIDER.stubFor(get("/sim/v1/payments/" + attempt).willReturn(notFound()));
        stubAccepted("PENDING");
        clock.advance(Duration.ofSeconds(11));
        statusCheck(intent).andExpect(jsonPath("$.view").value("PENDING"));
        PROVIDER.verify(2, postRequestedFor(urlEqualTo("/sim/v1/payments")).withHeader("Idempotency-Key", equalTo("ps-" + attempt)));
        assertThat(attempts(intent)).isEqualTo(1);
        assertThat(attemptColumn(attempt, "recovery_status")).as("positive provider evidence closes the reconciliation").isEqualTo("NONE");
        assertThat(audits(attempt, "INITIATION_RESENT")).isEqualTo(1);
    }

    /** Within the grace period a 404 may just be provider lag: never re-send yet. */
    @Test void providerNotFoundWithinGraceDoesNotReinitiate() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));
        String intent = createIntent(50_000);
        pay(intent);
        PROVIDER.stubFor(get("/sim/v1/payments/" + attemptId(intent)).willReturn(notFound()));
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("VERIFYING"));
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/sim/v1/payments")));
    }

    @Test void rejectedInitiationAllowsANewAttempt() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(400)));
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("FAILED")).andExpect(jsonPath("$.canPay").value(true));
        String first = attemptId(intent);
        assertThat(audits(first, "INITIATION_REJECTED")).isEqualTo(1);
        stubAccepted("PENDING");
        pay(intent).andExpect(jsonPath("$.view").value("PENDING"))          // same frozen instant: the LIVE attempt is shown
                   .andExpect(jsonPath("$.attempt.providerStatus").value("PENDING"));
        assertThat(attempts(intent)).isEqualTo(2);
        assertThat(attemptId(intent)).isNotEqualTo(first);
    }

    /** 1.8 hand-off: indeterminate initiation later verified FAILED frees the intent; the retry is a NEW attempt with a NEW key. */
    @Test void indeterminateInitiationLaterVerifiedFailedAllowsANewAttempt() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("VERIFYING"));
        String first = attemptId(intent);
        stubLookup(first, "SIM-FAILED01", "FAILED", 50_000);
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(jsonPath("$.view").value("FAILED")).andExpect(jsonPath("$.canPay").value(true))
                           .andExpect(jsonPath("$.status").value("OPEN"));
        assertThat(attemptColumn(first, "recovery_status")).isEqualTo("NONE");
        stubAccepted("PENDING");
        clock.advance(Duration.ofSeconds(1));
        pay(intent).andExpect(jsonPath("$.view").value("PENDING"));
        String second = attemptId(intent);
        assertThat(second).isNotEqualTo(first);
        assertThat(attempts(intent)).isEqualTo(2);
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/sim/v1/payments")).withHeader("Idempotency-Key", equalTo("ps-" + second)));
    }

    @Test void statusCheckCooldownIs429WithRetryAfter() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        stubLookup(attemptId(intent), "PENDING", 50_000);
        statusCheck(intent).andExpect(status().isOk());
        statusCheck(intent).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "5"))
            .andExpect(jsonPath("$.code").value("STATUS_CHECK_TOO_SOON"));
        clock.advance(Duration.ofSeconds(5));
        statusCheck(intent).andExpect(status().isOk());
    }

    @Test void lookupWithWrongAmountIsQuarantinedNotCredited() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);
        stubLookup(attempt, "SUCCEEDED", 60_000);
        statusCheck(intent).andExpect(jsonPath("$.view").value("UNDER_REVIEW")).andExpect(jsonPath("$.canPay").value(false));
        assertThat(fx.balance(wallet)).isZero();
        assertThat(attemptColumn(attempt, "provider_status")).isEqualTo("PENDING");
        assertThat(attemptColumn(attempt, "recovery_status")).isEqualTo("ESCALATED");
        assertThat(audits(attempt, "PROVIDER_DATA_MISMATCH")).isEqualTo(1);
    }

    /** A late/out-of-order PENDING (lookup or webhook) never downgrades a verified, credited payment. */
    @Test void staleStatusAfterCreditIsIgnored() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);
        stubLookup(attempt, "SUCCEEDED", 50_000);
        statusCheck(intent).andExpect(jsonPath("$.view").value("COMPLETED"));
        var stale = new ProviderPaymentSnapshot(attemptColumn(attempt, "provider_reference"), attempt, 50_000, "INR",
                                                ProviderStatus.PENDING, RecoveryEvidence.NONE);
        settlement.settle(UUID.fromString(attempt), stale, "LOOKUP");
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(jsonPath("$.view").value("COMPLETED"));
        assertThat(audits(attempt, "STALE_STATUS_IGNORED")).isEqualTo(1);
        assertThat(attemptColumn(attempt, "provider_status")).isEqualTo("SUCCEEDED");
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
    }

    @Test void otherCustomersIntentIsNotFoundLikeAnUnknownOne() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        UUID stranger = fx.customer("CUSTOMER"); fx.wallet(stranger, 0);
        String unknown = UUID.randomUUID().toString();
        String payOther = pay(stranger, intent).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"))
            .andReturn().getResponse().getContentAsString();
        String payUnknown = pay(stranger, unknown).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        assertThat(payOther.replace(intent, "ID")).isEqualTo(payUnknown.replace(unknown, "ID"));   // instance echoes the path
        String checkOther = statusCheck(stranger, intent).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        String checkUnknown = statusCheck(stranger, unknown).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        assertThat(checkOther.replace(intent, "ID")).isEqualTo(checkUnknown.replace(unknown, "ID"));
        assertThat(attempts(intent)).isZero();
        PROVIDER.verify(0, postRequestedFor(urlEqualTo("/sim/v1/payments")));
        statusCheck(intent).andExpect(status().isOk());        // a stranger's probe did not start the owner's cooldown
    }

    @Test void payRequiresAnIdempotencyKey() throws Exception {
        String intent = createIntent(50_000);
        mvc.perform(MockMvcRequestBuilders.post("/api/v1/topups/{id}/pay", intent).with(user(TestUsers.customer(customer))).with(csrf()))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_MISSING"));
        assertThat(attempts(intent)).isZero();
    }
}
