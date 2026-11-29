package com.payshield.common.web;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.IntegrationTest;
import com.payshield.support.TestUsers;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** The prod rate limits, scaled down: a client over budget gets 429 + Retry-After; other clients and webhooks are unaffected. */
@IntegrationTest
@TestPropertySource(properties = {"payshield.rate-limit.enabled=true", "payshield.rate-limit.api-per-minute=5",
                                  "payshield.rate-limit.writes-per-minute=2"})
class ApiRateLimitIT {
    @Autowired MockMvc mvc;

    @Test void aClientOverItsBudgetGets429WithRetryAfterAndOthersAreUnaffected() throws Exception {
        var alice = TestUsers.customer(); var bob = TestUsers.customer();
        for (int i = 0; i < 5; i++) mvc.perform(get("/api/v1/topups/" + UUID.randomUUID()).with(user(alice))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/topups/" + UUID.randomUUID()).with(user(alice)))
           .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"))
           .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        mvc.perform(get("/api/v1/topups/" + UUID.randomUUID()).with(user(bob))).andExpect(status().isNotFound());
    }

    @Test void writesHaveATighterBudget() throws Exception {
        var carol = TestUsers.customer();
        for (int i = 0; i < 2; i++) create(carol).andExpect(status().is4xxClientError());   // no wallet for this test user: 404, still counted
        create(carol).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }

    /** Webhooks are HMAC-authenticated and never throttled: a throttled retry would only delay a verified payment. */
    @Test void webhooksAreNeverRateLimited() throws Exception {
        for (int i = 0; i < 8; i++)
            mvc.perform(post("/api/v1/webhooks/simupi").contentType(MediaType.APPLICATION_JSON).content("{}"))
               .andExpect(status().isUnauthorized());                    // no signature: 401, never 429
    }

    private org.springframework.test.web.servlet.ResultActions create(com.payshield.identity.CustomerPrincipal who) throws Exception {
        return mvc.perform(post("/api/v1/topups").with(user(who)).with(csrf()).header("Idempotency-Key", UUID.randomUUID().toString())
            .contentType(MediaType.APPLICATION_JSON).content("{\"amountPaise\":10000,\"currency\":\"INR\"}"));
    }
}
