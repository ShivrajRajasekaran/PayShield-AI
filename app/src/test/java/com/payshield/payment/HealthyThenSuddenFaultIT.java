package com.payshield.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.payshield.reconciliation.ReconciliationJob;
import com.payshield.risk.telemetry.HealthWindows;
import com.payshield.support.TestUsers;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/**
 * §17 "Healthy conditions then sudden provider fault → prediction may miss it; reconciliation still resolves the case".
 * The REAL risk path (probes + model) says go, the provider then fails at initiation, and the durable reconciliation loop,
 * not the prediction and not the customer, settles the payment.
 */
class HealthyThenSuddenFaultIT extends PaymentApiTestSupport {
    @Autowired HealthWindows windows; @Autowired ReconciliationJob reconciliation;

    /** A slot of time no other IT's due attempts or provider-stat windows occupy. */
    @BeforeEach void isolate() { windows.clear(); clock.advance(Duration.ofDays(-45)); }

    void healthyProbes() {
        for (int i = 12; i >= 0; i--) {
            windows.merchant().record(clock.instant().minusSeconds(i * 5L), 120, true);
            windows.provider().record(clock.instant().minusSeconds(i * 5L), 250, true);
        }
    }

    @Test void aGoAssessmentFollowedByAProviderFaultIsStillResolvedByReconciliation() throws Exception {
        healthyProbes();
        String intent = createIntent(50_000);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/topups/{id}/risk", intent)
                .with(user(TestUsers.customer(customer))).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"clientProbe\":{\"samplesMs\":[80,90,85],\"failures\":0,\"attempts\":3}}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.gate").value(org.hamcrest.Matchers.oneOf("PAY", "PAY_WITH_CAUTION")));      // the prediction says go

        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));     // ...and then the provider faults
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/topups/{id}/pay", intent)
                .with(user(TestUsers.customer(customer))).with(csrf()).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"acknowledgeRisk\":false}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.view").value("VERIFYING"));        // never "failed": unknown
        String attempt = attemptId(intent);
        assertThat(attemptColumn(attempt, "provider_status")).isEqualTo("UNKNOWN");
        assertThat(fx.balance(wallet)).isZero();

        // the request DID reach the provider before it faulted; only a lookup can tell
        PROVIDER.stubFor(get("/sim/v1/payments/" + attempt).willReturn(okJson(
            "{\"providerReference\":\"SIM-FAULT001\",\"merchantReference\":\"" + attempt + "\",\"amountPaise\":50000,\"currency\":\"INR\",\"status\":\"SUCCEEDED\",\"recovery\":\"NONE\"}")));
        clock.advance(Duration.ofSeconds(11));                                               // past the re-check lease
        reconciliation.runOnce();

        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        assertThat(attemptColumn(attempt, "provider_reference")).isEqualTo("SIM-FAULT001");
        assertThat(jdbc.sql("select status || ':' || reason from reconciliation_cases where attempt_id = ?::uuid").param(attempt)
            .query(String.class).single()).isEqualTo("RESOLVED:INITIATION_UNKNOWN");
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/sim/v1/payments")));                    // no blind re-initiation
    }
}
