package com.payshield.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.jayway.jsonpath.JsonPath;
import com.payshield.support.*;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Customer-API helpers and SimUPI stubs for the payment flow ITs. */
abstract class PaymentApiTestSupport extends IntegrationTestBase {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx; UUID customer; UUID wallet;

    @BeforeEach void setUpCustomer() { fx = new Fixtures(jdbc); customer = fx.customer("CUSTOMER"); wallet = fx.wallet(customer, 0); }

    String createIntent(long paise) throws Exception {
        var body = mvc.perform(post("/api/v1/topups").with(user(TestUsers.customer(customer))).with(csrf())
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amountPaise\":" + paise + ",\"currency\":\"INR\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    ResultActions pay(String intentId) throws Exception { return pay(customer, intentId); }

    /**
     * Pays past the D3 risk gate with a fresh LOW assessment (gate behaviour itself is PaymentGateIT's subject). Unknown
     * intent ids get none, so ownership/404 behaviour is unchanged.
     */
    ResultActions pay(UUID who, String intentId) throws Exception {
        if (jdbc.sql("select count(*) from topup_intents where id = ?::uuid").param(intentId).query(Integer.class).single() == 1)
            fx.assessment(UUID.fromString(intentId), "LOW", false, clock.instant());
        return mvc.perform(post("/api/v1/topups/{id}/pay", intentId).with(user(TestUsers.customer(who))).with(csrf())
            .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content("{\"acknowledgeRisk\":false}"));
    }

    ResultActions statusCheck(String intentId) throws Exception { return statusCheck(customer, intentId); }

    ResultActions statusCheck(UUID who, String intentId) throws Exception {
        return mvc.perform(post("/api/v1/topups/{id}/status-check", intentId).with(user(TestUsers.customer(who))).with(csrf()));
    }

    /** 201 echoing the request, with a fresh provider reference. */
    static void stubAccepted(String status) {
        PROVIDER.stubFor(WireMock.post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
            .withTransformers("response-template")
            .withBody("{\"providerReference\":\"SIM-{{randomValue length=8 type='ALPHANUMERIC' uppercase=true}}\",\"merchantReference\":\"{{jsonPath request.body '$.merchantReference'}}\",\"amountPaise\":{{jsonPath request.body '$.amountPaise'}},\"currency\":\"INR\",\"status\":\"" + status + "\",\"recovery\":\"NONE\"}")));
    }

    String attemptId(String intentId) {
        return jdbc.sql("select id::text from payment_attempts where intent_id = ?::uuid order by provider_status = 'FAILED', created_at desc, id desc limit 1")
            .param(intentId).query(String.class).single();
    }

    String attemptColumn(String attemptId, String column) {
        return jdbc.sql("select " + column + "::text from payment_attempts where id = ?::uuid").param(attemptId).query(String.class).optional().orElse(null);
    }

    /** Lookup answer using the provider reference bound at initiation. */
    void stubLookup(String attemptId, String status, long paise) {
        stubLookup(attemptId, attemptColumn(attemptId, "provider_reference"), status, paise);
    }

    static void stubLookup(String attemptId, String providerReference, String status, long paise) {
        stubLookup(attemptId, providerReference, status, paise, "NONE");
    }

    static void stubLookup(String attemptId, String providerReference, String status, long paise, String recovery) {
        PROVIDER.stubFor(get("/sim/v1/payments/" + attemptId).willReturn(okJson(
            "{\"providerReference\":\"" + providerReference + "\",\"merchantReference\":\"" + attemptId + "\",\"amountPaise\":" + paise
                + ",\"currency\":\"INR\",\"status\":\"" + status + "\",\"recovery\":\"" + recovery + "\"}")));
    }

    int audits(String attemptId, String action) {
        return jdbc.sql("select count(*) from audit_events where entity_id = ?::uuid and action = ?").params(attemptId, action).query(Integer.class).single();
    }

    int audits(String attemptId) {
        return jdbc.sql("select count(*) from audit_events where entity_id = ?::uuid").param(attemptId).query(Integer.class).single();
    }

    int attempts(String intentId) {
        return jdbc.sql("select count(*) from payment_attempts where intent_id = ?::uuid").param(intentId).query(Integer.class).single();
    }
}
