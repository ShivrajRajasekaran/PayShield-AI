package com.payshield;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.jayway.jsonpath.JsonPath;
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

/** Task 3.7: one correlation id per request, end to end (response, logs' MDC, audit rows, the provider call); domain metrics. */
class ObservabilityIT extends IntegrationTestBase {
    static final String UUID_RE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx; UUID customer;

    @BeforeEach void setUp() { fx = new Fixtures(jdbc); customer = fx.customer("CUSTOMER"); fx.wallet(customer, 0); }

    String createIntent(String cid) throws Exception {
        var req = post("/api/v1/topups").with(user(TestUsers.customer(customer))).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", UUID.randomUUID().toString()).content("{\"amountPaise\":50000,\"currency\":\"INR\"}");
        if (cid != null) req.header("X-Correlation-Id", cid);
        return JsonPath.read(mvc.perform(req).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.id");
    }

    @Test void everyResponseCarriesACorrelationIdEvenWhenSecurityRejectsTheRequest() throws Exception {
        mvc.perform(get("/api/v1/wallet")).andExpect(status().isUnauthorized()).andExpect(header().string("X-Correlation-Id", org.hamcrest.Matchers.matchesPattern(UUID_RE)));
        mvc.perform(get("/login")).andExpect(header().string("X-Correlation-Id", org.hamcrest.Matchers.matchesPattern(UUID_RE)));
    }

    @Test void aValidIncomingIdIsEchoedAndAnInvalidOneIsReplacedNeverReflected() throws Exception {
        mvc.perform(get("/login").header("X-Correlation-Id", "client-trace-0001")).andExpect(header().string("X-Correlation-Id", "client-trace-0001"));
        for (String bad : new String[] {"<script>alert(1)</script>", "short", "x".repeat(65), "a b c d e f g h", "line\nbreak-0000"})
            mvc.perform(get("/login").header("X-Correlation-Id", bad)).andExpect(header().string("X-Correlation-Id", org.hamcrest.Matchers.matchesPattern(UUID_RE)));
    }

    @Test void theRequestIdReachesTheAuditTrailAndTheProviderCall() throws Exception {
        String intent = createIntent("test-cid-12345678");
        assertThat(jdbc.sql("select correlation_id from audit_events where entity_id = ?::uuid and action = 'INTENT_CREATED'").param(intent)
            .query(String.class).single()).isEqualTo("test-cid-12345678");

        PROVIDER.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post("/sim/v1/payments").willReturn(aResponse().withStatus(201)
            .withHeader("Content-Type", "application/json").withTransformers("response-template")
            .withBody("{\"providerReference\":\"SIM-OBS00001\",\"merchantReference\":\"{{jsonPath request.body '$.merchantReference'}}\",\"amountPaise\":50000,\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}")));
        fx.assessment(UUID.fromString(intent), "LOW", false, clock.instant());
        mvc.perform(post("/api/v1/topups/{id}/pay", intent).with(user(TestUsers.customer(customer))).with(csrf())
                .header("Idempotency-Key", UUID.randomUUID().toString()).header("X-Correlation-Id", "pay-cid-87654321")
                .contentType(MediaType.APPLICATION_JSON).content("{\"acknowledgeRisk\":false}"))
            .andExpect(status().isOk());
        PROVIDER.verify(postRequestedFor(urlEqualTo("/sim/v1/payments")).withHeader("X-Correlation-Id", equalTo("pay-cid-87654321")));
        assertThat(jdbc.sql("select count(*) from audit_events where correlation_id = 'pay-cid-87654321'").query(Integer.class).single())
            .isGreaterThanOrEqualTo(2);                                            // attempt created + initiation accepted

        mvc.perform(get("/actuator/metrics/payshield.provider.calls").param("tag", "op:initiate").with(user(TestUsers.admin())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.availableTags[*].tag").value(org.hamcrest.Matchers.hasItem("outcome")));
    }

    @Test void domainMetricsAreExposedToAdminsWithLowCardinalityTags() throws Exception {
        createIntent(null);
        mvc.perform(post("/api/v1/webhooks/simupi").contentType(MediaType.APPLICATION_JSON).content("{}").header("PayShield-Signature", "t=1,v1=00"))
            .andExpect(status().isUnauthorized());
        var admin = user(TestUsers.admin());
        mvc.perform(get("/actuator/metrics/payshield.webhook.received").with(admin)).andExpect(status().isOk())
            .andExpect(jsonPath("$.availableTags[*].tag").value(org.hamcrest.Matchers.hasItem("outcome")));
        mvc.perform(get("/actuator/metrics/payshield.reconciliation.cases").with(admin)).andExpect(status().isOk())
            .andExpect(jsonPath("$.availableTags[*].tag").value(org.hamcrest.Matchers.hasItem("status")));
        mvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());          // anonymous never sees the catalogue
        String catalogue = mvc.perform(get("/actuator/metrics").with(admin)).andReturn().getResponse().getContentAsString();
        assertThat(catalogue).contains("payshield.webhook.received", "payshield.reconciliation.cases", "http.server.requests");
    }
}
