package com.payshield;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.payshield.identity.CustomerRegistration;
import com.payshield.identity.Role;
import com.payshield.support.IntegrationTestBase;
import com.payshield.support.TestWebhooks;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

/**
 * CLAUDE.md invariant 6, as a test: drive a real journey at DEBUG (sign-in, top-up, risk, pay, a signed and a forged
 * webhook, reconciliation) and assert the captured logs contain no credential, secret, signature, email or request body.
 */
@ExtendWith(OutputCaptureExtension.class)
class LogHygieneIT extends IntegrationTestBase {
    static final String PASSWORD = "Pw-For-Log-Test-123", WEBHOOK_SECRET = "whsec_test_primary_00000000000000000";
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc; @Autowired CustomerRegistration registration;
    @Autowired com.payshield.reconciliation.ReconciliationJob reconciliation;

    @Test void aFullJourneyLogsNoSecretsOrPii(CapturedOutput output) throws Exception {
        String email = "hygiene-" + UUID.randomUUID().toString().substring(0, 8) + "@payshield.test";
        registration.register(email, PASSWORD, Role.CUSTOMER);
        var session = (MockHttpSession) mvc.perform(post("/login").with(csrf()).param("username", email).param("password", PASSWORD))
            .andExpect(status().is3xxRedirection()).andReturn().getRequest().getSession();
        mvc.perform(post("/login").with(csrf()).param("username", email).param("password", "Wrong-" + PASSWORD)).andExpect(status().is3xxRedirection());

        String intent = JsonPath.read(mvc.perform(post("/api/v1/topups").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", UUID.randomUUID().toString()).content("{\"amountPaise\":50000,\"currency\":\"INR\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.id");
        mvc.perform(post("/api/v1/topups/{id}/risk", intent).session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"clientProbe\":{\"samplesMs\":[80,90,85],\"failures\":0,\"attempts\":3}}")).andExpect(status().isCreated());
        jdbc.sql("update risk_assessments set level = 'LOW', score = 5, hard_outage = false where intent_id = ?::uuid").param(intent).update();

        PROVIDER.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post("/sim/v1/payments").willReturn(aResponse().withStatus(201)
            .withHeader("Content-Type", "application/json").withTransformers("response-template")
            .withBody("{\"providerReference\":\"SIM-HYG00001\",\"merchantReference\":\"{{jsonPath request.body '$.merchantReference'}}\",\"amountPaise\":50000,\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}")));
        mvc.perform(post("/api/v1/topups/{id}/pay", intent).session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", UUID.randomUUID().toString()).content("{\"acknowledgeRisk\":true}")).andExpect(status().isOk());
        String attempt = jdbc.sql("select id::text from payment_attempts where intent_id = ?::uuid").param(intent).query(String.class).single();

        String event = """
            {"eventId":"evt_hyg_%s","type":"payment.succeeded","occurredAt":"%s","data":{"providerReference":"SIM-HYG00001","merchantReference":"%s","amountPaise":50000,"currency":"INR","status":"SUCCEEDED","recovery":"NONE"}}"""
            .formatted(UUID.randomUUID().toString().substring(0, 8), clock.instant(), attempt);
        byte[] body = event.getBytes(StandardCharsets.UTF_8);
        String signature = TestWebhooks.sign(WEBHOOK_SECRET, clock.instant().getEpochSecond(), body);
        mvc.perform(post("/api/v1/webhooks/simupi").contentType(MediaType.APPLICATION_JSON).content(body)
            .header("PayShield-Signature", TestWebhooks.sign("whsec_forged_forged_forged_forged_000", clock.instant().getEpochSecond(), body)))
            .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/webhooks/simupi").contentType(MediaType.APPLICATION_JSON).content(body).header("PayShield-Signature", signature))
            .andExpect(status().isOk());
        reconciliation.runOnce();

        String logs = output.getAll();
        assertThat(logs).as("captured something").contains("webhook");
        assertThat(logs).doesNotContain(PASSWORD, email, WEBHOOK_SECRET, "whsec_", signature.substring(signature.indexOf("v1=")), "v1=",
                                        "\"amountPaise\":", "Bearer ", "test-sim-api-key", "PayShield-Signature:", "JSESSIONID", "_csrf");
    }
}
