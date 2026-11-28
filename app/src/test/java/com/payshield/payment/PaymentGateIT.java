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
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/** D3 graduated consent enforced on the server: the UI cannot be skipped. */
class PaymentGateIT extends PaymentApiTestSupport {
    @Autowired HealthWindows windows;
    UUID intentId;

    @BeforeEach void setUpGate() throws Exception {
        windows.clear();
        stubAccepted("PENDING");
        intentId = UUID.fromString(createIntent(50_000));
    }

    /** Raw /pay WITHOUT the support helper's automatic LOW assessment. */
    ResultActions rawPay(boolean ack) throws Exception {
        return mvc.perform(post("/api/v1/topups/{id}/pay", intentId).with(user(TestUsers.customer(customer))).with(csrf())
            .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content("{\"acknowledgeRisk\":" + ack + "}"));
    }
    void noProviderCall() { PROVIDER.verify(0, postRequestedFor(urlEqualTo("/sim/v1/payments"))); }

    @Test void payingWithoutAnAssessmentIsRefused() throws Exception {
        rawPay(false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RISK_ASSESSMENT_REQUIRED"));
        noProviderCall();
        assertThat(attempts(intentId.toString())).isZero();
    }

    @Test void anExpiredAssessmentIsRefused() throws Exception {
        fx.assessment(intentId, "LOW", false, clock.instant());
        // past the 30 s TTL, not ON it: PostgreSQL keeps microseconds (rounded) while the clock has sub-µs digits
        clock.advance(Duration.ofSeconds(31));
        rawPay(false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RISK_ASSESSMENT_EXPIRED"));
        noProviderCall();
    }

    @Test void highNeedsAnAcknowledgementWhichIsRecordedAndAudited() throws Exception {
        UUID a = fx.assessment(intentId, "HIGH", false, clock.instant());
        rawPay(false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACKNOWLEDGEMENT_REQUIRED"));
        noProviderCall();
        rawPay(true).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("PENDING"));
        assertThat(jdbc.sql("select acknowledged_at is not null from risk_assessments where id = ?").param(a).query(Boolean.class).single()).isTrue();
        assertThat(audits(intentId.toString(), "RISK_ACKNOWLEDGED")).isEqualTo(1);
        assertThat(jdbc.sql("select risk_assessment_id from payment_attempts where intent_id = ?").param(intentId).query(UUID.class).single()).isEqualTo(a);
    }

    @Test void unknownBehavesLikeHigh() throws Exception {
        fx.assessment(intentId, "UNKNOWN", false, clock.instant());
        rawPay(false).andExpect(jsonPath("$.code").value("ACKNOWLEDGEMENT_REQUIRED"));
        rawPay(true).andExpect(status().isOk());
    }

    @Test void aHardOutageBlocksEvenWithAnAcknowledgement() throws Exception {
        fx.assessment(intentId, "HIGH", true, clock.instant());
        rawPay(true).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("HARD_OUTAGE"));
        noProviderCall();
    }

    @Test void aHardOutageThatStartedAfterALowAssessmentStillBlocks() throws Exception {
        fx.assessment(intentId, "LOW", false, clock.instant());
        for (int i = 2; i >= 0; i--) windows.merchant().record(clock.instant().minusMillis(i), 5_000, false);
        rawPay(false).andExpect(jsonPath("$.code").value("HARD_OUTAGE"));
        noProviderCall();
    }

    @Test void lowAndMediumPayWithoutAnAcknowledgementAndLinkTheAssessment() throws Exception {
        UUID a = fx.assessment(intentId, "MEDIUM", false, clock.instant());
        rawPay(false).andExpect(status().isOk());
        assertThat(jdbc.sql("select risk_assessment_id from payment_attempts where intent_id = ?").param(intentId).query(UUID.class).single()).isEqualTo(a);
        assertThat(audits(intentId.toString(), "RISK_ACKNOWLEDGED")).isZero();
    }

    /** decisions.md trip-wire: the gate sits AFTER the live-attempt short-circuit, so a repeat click is never re-gated. */
    @Test void aRepeatClickOnAnInFlightAttemptIsNotReGated() throws Exception {
        fx.assessment(intentId, "LOW", false, clock.instant());
        rawPay(false).andExpect(status().isOk());
        clock.advance(Duration.ofMinutes(5));                                // assessment long expired
        rawPay(false).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("PENDING"));
        assertThat(attempts(intentId.toString())).isEqualTo(1);
    }
}
