package com.payshield.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.risk.telemetry.HealthWindows;
import com.payshield.support.TestUsers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/**
 * §14: POST /pay is idempotent per (customer, Idempotency-Key). Same key + same request replays the first answer's
 * CURRENT state and never charges again; the same key with a different request is a 409 ProblemDetail.
 */
class PaymentIdempotencyIT extends PaymentApiTestSupport {
    @Autowired HealthWindows windows;
    String intent; String key;

    @BeforeEach void setUpIntent() throws Exception {
        windows.clear();
        stubAccepted("PENDING");
        intent = createIntent(50_000);
        key = UUID.randomUUID().toString();
    }

    ResultActions payWith(UUID who, String intentId, String idemKey, boolean ack) throws Exception {
        return mvc.perform(post("/api/v1/topups/{id}/pay", intentId).with(user(TestUsers.customer(who))).with(csrf())
            .header("Idempotency-Key", idemKey).contentType(MediaType.APPLICATION_JSON).content("{\"acknowledgeRisk\":" + ack + "}"));
    }
    ResultActions payWith(String idemKey, boolean ack) throws Exception { return payWith(customer, intent, idemKey, ack); }
    void low(String intentId) { fx.assessment(UUID.fromString(intentId), "LOW", false, clock.instant()); }
    void providerCalls(int n) { PROVIDER.verify(n, postRequestedFor(urlEqualTo("/sim/v1/payments"))); }

    @Test void theSameKeyAndBodyReplaysWithoutASecondProviderCall() throws Exception {
        low(intent);
        payWith(key, false).andExpect(status().isOk()).andExpect(header().doesNotExist("Idempotent-Replayed"));
        clock.advance(Duration.ofMinutes(2));                                    // the assessment is long expired: a replay is not re-gated
        payWith(key, false).andExpect(status().isOk()).andExpect(header().string("Idempotent-Replayed", "true"))
            .andExpect(jsonPath("$.view").value("PENDING")).andExpect(jsonPath("$.attempt.providerReference").isNotEmpty());
        providerCalls(1);
        assertThat(attempts(intent)).isEqualTo(1);
    }

    @Test void theSameKeyWithADifferentBodyIsA409ProblemDetail() throws Exception {
        low(intent);
        payWith(key, false).andExpect(status().isOk());
        payWith(key, true).andExpect(status().isConflict())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.type").value("urn:payshield:problem:IDEMPOTENCY_KEY_REUSED"))
            .andExpect(jsonPath("$.title").value("Idempotency key reused"))
            .andExpect(jsonPath("$.status").value(409))
            .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"))
            .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(key))));
        providerCalls(1);
    }

    @Test void theSameKeyOnAnotherIntentIsA409AndCreatesNothing() throws Exception {
        low(intent);
        payWith(key, false).andExpect(status().isOk());
        String other = createIntent(20_000); low(other);
        payWith(customer, other, key, false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        assertThat(attempts(other)).isZero();
        assertThat(jdbc.sql("select status from topup_intents where id = ?::uuid").param(other).query(String.class).single()).isEqualTo("OPEN");
        providerCalls(1);
    }

    /** The case one-live-attempt-per-intent cannot catch: after a verified failure the intent is payable again. */
    @Test void aRetriedRequestAfterAVerifiedFailureNeverChargesAgain() throws Exception {
        stubAccepted("FAILED");
        low(intent);
        payWith(key, false).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("FAILED"));
        payWith(key, false).andExpect(status().isOk()).andExpect(header().string("Idempotent-Replayed", "true"))
            .andExpect(jsonPath("$.view").value("FAILED"));
        providerCalls(1);
        assertThat(attempts(intent)).isEqualTo(1);
        low(intent);
        payWith(UUID.randomUUID().toString(), false).andExpect(status().isOk());   // a NEW key is a deliberate new payment
        assertThat(attempts(intent)).isEqualTo(2);
    }

    @Test void aGateRefusalDoesNotConsumeTheKey() throws Exception {
        fx.assessment(UUID.fromString(intent), "HIGH", false, clock.instant());
        payWith(key, false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACKNOWLEDGEMENT_REQUIRED"));
        payWith(key, true).andExpect(status().isOk()).andExpect(header().doesNotExist("Idempotent-Replayed"));
        providerCalls(1);
    }

    @Test void keysAreScopedPerCustomer() throws Exception {
        low(intent);
        payWith(key, false).andExpect(status().isOk());
        UUID other = fx.customer("CUSTOMER"); UUID otherWallet = fx.wallet(other, 0);
        UUID otherIntent = fx.intent(other, otherWallet, 30_000, "OPEN"); low(otherIntent.toString());
        payWith(other, otherIntent.toString(), key, false).andExpect(status().isOk()).andExpect(header().doesNotExist("Idempotent-Replayed"));
        assertThat(attempts(otherIntent.toString())).isEqualTo(1);
    }

    @Test void aStrangerReusingAKeyGets404NotAConflict() throws Exception {
        low(intent);
        payWith(key, false).andExpect(status().isOk());
        payWith(fx.customer("CUSTOMER"), intent, key, true).andExpect(status().isNotFound());
    }

    /** A second key joining the live attempt is bound too, so its own later reuse is checked like any other. */
    @Test void aJoiningRequestBindsItsKey() throws Exception {
        low(intent);
        payWith(key, false).andExpect(status().isOk());
        String second = UUID.randomUUID().toString();
        payWith(second, false).andExpect(status().isOk()).andExpect(header().doesNotExist("Idempotent-Replayed"));
        payWith(second, true).andExpect(status().isConflict());
        providerCalls(1);
    }

    @Test void concurrentRequestsWithOneKeyMakeOneAttemptAndOneProviderCall() throws Exception {
        low(intent);
        var start = new CountDownLatch(1);
        List<Future<Integer>> codes = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 6; i++) codes.add(pool.submit(() -> { start.await(); return payWith(key, false).andReturn().getResponse().getStatus(); }));
            start.countDown();
        }
        for (var c : codes) assertThat(c.get()).isEqualTo(200);
        providerCalls(1);
        assertThat(attempts(intent)).isEqualTo(1);
    }

    @Test void concurrentReuseOfOneKeyAcrossTwoIntentsLetsExactlyOneWin() throws Exception {
        String other = createIntent(20_000);
        low(intent); low(other);
        var start = new CountDownLatch(1);
        Future<Integer> a, b;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            a = pool.submit(() -> { start.await(); return payWith(customer, intent, key, false).andReturn().getResponse().getStatus(); });
            b = pool.submit(() -> { start.await(); return payWith(customer, other, key, false).andReturn().getResponse().getStatus(); });
            start.countDown();
        }
        assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(200, 409);
        assertThat(attempts(intent) + attempts(other)).isEqualTo(1);
        providerCalls(1);
    }
}
