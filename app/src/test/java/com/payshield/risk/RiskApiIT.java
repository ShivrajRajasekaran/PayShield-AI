package com.payshield.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.risk.telemetry.HealthWindows;
import com.payshield.support.Fixtures;
import com.payshield.support.IntegrationTestBase;
import com.payshield.support.TestUsers;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

class RiskApiIT extends IntegrationTestBase {
    static final String CLIENT = "{\"clientProbe\":{\"samplesMs\":[80,90,85],\"failures\":0,\"attempts\":3}}";
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc; @Autowired HealthWindows windows;
    Fixtures fx; UUID customer, wallet, intent;

    /**
     * A day earlier than wall-clock "now": other ITs' payment_attempts fall outside every provider-stat window (so
     * "provider metrics missing" holds regardless of test order), while fixture intents (expiring 15 min after wall-clock
     * now) stay payable.
     */
    @BeforeEach void setUp() {
        windows.clear();
        clock.advance(java.time.Duration.ofDays(-1));
        fx = new Fixtures(jdbc); customer = fx.customer("CUSTOMER"); wallet = fx.wallet(customer, 0); intent = fx.intent(customer, wallet, 50_000, "OPEN");
    }

    void healthyProbes() {
        for (int i = 12; i >= 0; i--) {
            windows.merchant().record(clock.instant().minusSeconds(i * 5L), 120, true);
            windows.provider().record(clock.instant().minusSeconds(i * 5L), 250, true);
        }
    }

    ResultActions assess(UUID who, UUID id, String body) throws Exception {
        return mvc.perform(post("/api/v1/topups/{id}/risk", id).with(user(TestUsers.customer(who))).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test void healthyConditionsAreScoredByTheModelWithSignalsAndA30SecondExpiry() throws Exception {
        healthyProbes();
        assess(customer, intent, CLIENT).andExpect(status().isCreated())
            .andExpect(jsonPath("$.level").value(oneOf("LOW", "MEDIUM")))
            .andExpect(jsonPath("$.riskIndex").value(both(greaterThanOrEqualTo(0)).and(lessThanOrEqualTo(100))))
            .andExpect(jsonPath("$.modelVersion").value("risk-lr-v1"))
            .andExpect(jsonPath("$.expiresInSeconds").value(30))
            .andExpect(jsonPath("$.telemetryComplete").value(false))                    // < 5 prior attempts: provider stats unknown
            .andExpect(jsonPath("$.reasons[*].code").value(hasItem("PROVIDER_METRICS_MISSING")))
            .andExpect(jsonPath("$.reasons[0].label").value(not(emptyOrNullString())))
            .andExpect(jsonPath("$.signals", hasSize(3)))
            .andExpect(jsonPath("$.signals[0].name").value("Merchant response time"))
            .andExpect(jsonPath("$.assessmentId").isNotEmpty());

        assertThat(jdbc.sql("select features_json::text from risk_assessments where intent_id = ?").param(intent).query(String.class).single())
            .contains("merchantAgeMs").doesNotContain("@");
        assertThat(jdbc.sql("select count(*) from audit_events where action = 'RISK_ASSESSED' and entity_id = ?").param(intent).query(Integer.class).single()).isEqualTo(1);
    }

    @Test void aSecondCheckWithinTheCooldownIs429WithRetryAfter() throws Exception {
        healthyProbes();
        assess(customer, intent, CLIENT).andExpect(status().isCreated());
        assess(customer, intent, CLIENT).andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("RECHECK_TOO_SOON")).andExpect(header().exists("Retry-After"));
    }

    /**
     * §17 "Degraded conditions before payment → risk warning; customer can recheck according to policy": a warning that
     * blocks a plain Pay, a recheck refused inside the cooldown, then an allowed recheck that reflects recovered conditions.
     */
    @Test void aWarningCanBeRecheckedAfterTheCooldownAndReflectsRecoveredConditions() throws Exception {
        assess(customer, intent, CLIENT).andExpect(status().isCreated())                     // no telemetry yet: degraded/unknown
            .andExpect(jsonPath("$.level").value("UNKNOWN")).andExpect(jsonPath("$.gate").value("ACKNOWLEDGE_TO_CONTINUE"));
        healthyProbes();
        assess(customer, intent, CLIENT).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "5"));
        clock.advance(java.time.Duration.ofSeconds(5));
        healthyProbes();                                                                     // conditions recovered
        assess(customer, intent, CLIENT).andExpect(status().isCreated())
            .andExpect(jsonPath("$.level").value(oneOf("LOW", "MEDIUM"))).andExpect(jsonPath("$.gate").value(org.hamcrest.Matchers.oneOf("PAY", "PAY_WITH_CAUTION")));
        assertThat(jdbc.sql("select count(*) from risk_assessments where intent_id = ?").param(intent).query(Integer.class).single()).isEqualTo(2);
    }

    @Test void noTelemetryIsUnknownWithoutAScore() throws Exception {
        assess(customer, intent, CLIENT).andExpect(status().isCreated())
            .andExpect(jsonPath("$.level").value("UNKNOWN"))
            .andExpect(jsonPath("$.riskIndex").value(nullValue()))
            .andExpect(jsonPath("$.recommendation").value("RECHECK_BEFORE_PAYING"))
            .andExpect(jsonPath("$.gate").value("ACKNOWLEDGE_TO_CONTINUE"))
            .andExpect(jsonPath("$.reasons[*].code").value(hasItem("TELEMETRY_MISSING")))
            .andExpect(jsonPath("$.signals[0].tone").value("unknown"));
    }

    @Test void aMissingClientProbeIsUnknownToo() throws Exception {
        healthyProbes();
        assess(customer, intent, "{}").andExpect(status().isCreated()).andExpect(jsonPath("$.level").value("UNKNOWN"));
    }

    @Test void consecutiveMerchantFailuresBlockPayment() throws Exception {
        healthyProbes();
        for (int i = 2; i >= 0; i--) windows.merchant().record(clock.instant().minusMillis(i), 5_000, false);
        assess(customer, intent, CLIENT).andExpect(status().isCreated())
            .andExpect(jsonPath("$.gate").value("BLOCKED")).andExpect(jsonPath("$.hardOutage").value(true))
            .andExpect(jsonPath("$.recommendation").value("PAYMENT_UNAVAILABLE"))
            .andExpect(jsonPath("$.reasons[0].code").value("MERCHANT_OUTAGE"));
    }

    @Test void anotherCustomersIntentIs404AndUnknownIdsLookTheSame() throws Exception {
        healthyProbes();
        UUID stranger = fx.customer("CUSTOMER");
        assess(stranger, intent, CLIENT).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        assess(stranger, UUID.randomUUID(), CLIENT).andExpect(status().isNotFound());
        assertThat(jdbc.sql("select count(*) from risk_assessments where intent_id = ?").param(intent).query(Integer.class).single()).isZero();
    }

    @Test void aClosedIntentCannotBeAssessed() throws Exception {
        UUID closed = fx.intent(customer, wallet, 50_000, "CLOSED");
        assess(customer, closed, CLIENT).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INTENT_NOT_PAYABLE"));
    }

    @Test void malformedProbesAre400AndCsrfIsRequired() throws Exception {
        assess(customer, intent, "{\"clientProbe\":{\"samplesMs\":[\"fast\"],\"failures\":0,\"attempts\":1}}").andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/topups/{id}/risk", intent).with(user(TestUsers.customer(customer))).contentType(MediaType.APPLICATION_JSON).content(CLIENT))
            .andExpect(status().isForbidden());
    }
}
