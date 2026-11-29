package com.payshield;

import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.Fixtures;
import com.payshield.support.IntegrationTestBase;
import com.payshield.support.TestUsers;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Task 3.6: object-level authorisation, RBAC, CSRF scope, actuator exposure, error hygiene and headers in one place. */
class SecurityHardeningIT extends IntegrationTestBase {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx; UUID owner, stranger, intent, admin;

    @BeforeEach void setUp() {
        fx = new Fixtures(jdbc);
        owner = fx.customer("CUSTOMER"); var w = fx.wallet(owner, 0); intent = fx.intent(owner, w, 50_000, "OPEN");
        stranger = fx.customer("CUSTOMER"); fx.wallet(stranger, 0);
        admin = fx.customer("ADMIN");
    }

    RequestPostProcessor as(UUID who) { return user(TestUsers.customer(who)); }
    RequestPostProcessor asAdmin() { return user(TestUsers.admin(admin)); }
    ResultActions json(MockHttpServletRequestBuilder req, String body) throws Exception {
        return mvc.perform(req.with(csrf()).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", UUID.randomUUID().toString()).content(body));
    }

    // ------------------------------------------------------------------ object-level authorisation (OWASP API1)

    @Test void anotherCustomersTopupIsIndistinguishableFromAMissingOneOnEveryRoute() throws Exception {
        for (var req : new MockHttpServletRequestBuilder[] {
                get("/api/v1/topups/{id}", intent), post("/api/v1/topups/{id}/pay", intent),
                post("/api/v1/topups/{id}/status-check", intent), post("/api/v1/topups/{id}/risk", intent)})
            json(req.with(as(stranger)), "{}").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(get("/topups/{id}", intent).with(as(stranger))).andExpect(status().isNotFound());
        mvc.perform(get("/topups/{id}", UUID.randomUUID()).with(as(stranger))).andExpect(status().isNotFound());
        mvc.perform(get("/topups/{id}", intent).with(as(owner))).andExpect(status().isOk());
    }

    // ------------------------------------------------------------------ function-level authorisation (RBAC)

    @ParameterizedTest @ValueSource(strings = {"/admin/reconciliation", "/api/v1/admin/reconciliation", "/actuator/metrics", "/actuator/info"})
    void adminSurfacesAreForbiddenToCustomers(String path) throws Exception {
        mvc.perform(get(path).with(as(owner))).andExpect(status().isForbidden());
    }

    @Test void anonymousCallersAreSentToSignInOrGet401() throws Exception {
        mvc.perform(get("/admin/reconciliation")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        mvc.perform(get("/api/v1/admin/reconciliation")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
    }

    @Test void adminsCannotUseTheCustomerApi() throws Exception {
        mvc.perform(get("/api/v1/wallet").with(asAdmin())).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/topups/{id}", intent).with(asAdmin())).andExpect(status().isForbidden());
    }

    @Test void actuatorExposesOnlyHealthPubliclyAndNothingSensitiveToAnyone() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").exists())
            .andExpect(jsonPath("$.components").doesNotExist());
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/metrics").with(asAdmin())).andExpect(status().isOk());
        for (String p : new String[] {"/actuator/env", "/actuator/configprops", "/actuator/heapdump", "/actuator/loggers", "/actuator/beans"})
            mvc.perform(get(p).with(asAdmin())).andExpect(status().isNotFound());
    }

    // -------------------------------------------------------------------------------------------------- CSRF

    @Test void csrfIsRequiredEverywhereExceptTheWebhookRoute() throws Exception {
        mvc.perform(post("/api/v1/topups").with(as(owner)).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", UUID.randomUUID().toString()).content("{\"amountPaise\":50000,\"currency\":\"INR\"}"))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(post("/api/v1/admin/reconciliation/{id}/recheck", UUID.randomUUID()).with(asAdmin()))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        // the exemption reaches the HMAC check (401), it does not open the route
        mvc.perform(post("/api/v1/webhooks/simupi").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isUnauthorized());
        // ... and only for POST: any other method on it is an unauthenticated request
        mvc.perform(get("/api/v1/webhooks/simupi")).andExpect(status().isUnauthorized());
        // ... and only one path segment deep
        mvc.perform(post("/api/v1/webhooks/simupi/extra").with(as(owner)).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isForbidden());
    }

    // ---------------------------------------------------------------------------------- error hygiene

    @Test void errorsAreProblemDetailsThatNeverLeakInternals() throws Exception {
        var forbidden = anyOf(containsString("Exception"), containsString("org."), containsString("SQL"), containsString("tools.jackson"),
                              containsString("at com."), containsString("payshield.test"));
        mvc.perform(post("/api/v1/topups").with(as(owner)).with(csrf()).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"amountPaise\": 500.5, \"currency\":"))
            .andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(content().string(not(forbidden)));
        mvc.perform(get("/api/v1/nope").with(as(owner))).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("NOT_FOUND")).andExpect(content().string(not(forbidden)));
        mvc.perform(get("/api/v1/topups/not-a-uuid").with(as(owner))).andExpect(status().isBadRequest()).andExpect(content().string(not(forbidden)));
    }

    @Test void apiResponsesCarryHardeningHeadersAndAreNeverCached() throws Exception {
        mvc.perform(get("/api/v1/wallet").with(as(owner))).andExpect(status().isOk())
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("X-Frame-Options", "DENY"))
            .andExpect(header().string("Cache-Control", containsString("no-store")))
            .andExpect(header().string("Content-Security-Policy", containsString("frame-ancestors 'none'")));
    }

    @Test void massAssignmentOfServerOwnedFieldsIsIgnored() throws Exception {
        String body = json(post("/api/v1/topups").with(as(owner)),
                "{\"amountPaise\":50000,\"currency\":\"INR\",\"status\":\"CLOSED\",\"customerId\":\"" + stranger + "\",\"canPay\":false}")
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("OPEN")).andExpect(jsonPath("$.canPay").value(true))
            .andReturn().getResponse().getContentAsString();
        String id = com.jayway.jsonpath.JsonPath.read(body, "$.id");
        org.assertj.core.api.Assertions.assertThat(jdbc.sql("select customer_id from topup_intents where id = ?::uuid").param(id)
            .query(UUID.class).single()).isEqualTo(owner);
    }
}
