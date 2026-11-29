package com.payshield.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.IntegrationTestBase;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/** Public demo access: one click gives a visitor a private, throwaway customer account. No personal data is asked for. */
class GuestAccessIT extends IntegrationTestBase {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc; @Autowired JsonMapper json; @Autowired CustomerRegistration registration;

    /**
     * Every test gets its own hourly rate-limit window: the limiter shares the app's clock, which the base class resets to
     * wall time before each test, so a constant offset would put every test in the SAME window.
     */
    private static int window;
    @BeforeEach void freshWindow() { clock.advance(Duration.ofHours(2L * ++window)); }

    MockHttpSession startGuest() throws Exception {
        var session = new MockHttpSession();
        mvc.perform(post("/demo/guest").session(session).with(csrf())).andExpect(redirectedUrl("/wallet"));
        return session;
    }

    @Test void aGuestGetsAPrivateWalletWithoutEnteringAnyData() throws Exception {
        long before = guests();
        var session = startGuest();
        mvc.perform(get("/wallet").session(session)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/wallet").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.balancePaise").value(0));
        assertThat(guests()).isEqualTo(before + 1);
        // a reserved, non-routable address: nothing a visitor typed, nothing that can receive mail
        assertThat(jdbc.sql("select email from customers where email like 'guest-%' order by created_at desc limit 1").query(String.class).single())
            .matches("guest-[0-9a-f]{16}@guest\\.payshield\\.invalid");
    }

    @Test void twoGuestsCannotSeeEachOthersTopups() throws Exception {
        var alice = startGuest(); var bob = startGuest();
        String body = mvc.perform(post("/api/v1/topups").session(alice).with(csrf()).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"amountPaise\":10000,\"currency\":\"INR\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = json.readTree(body).get("id").asString();
        mvc.perform(get("/api/v1/topups/" + id).session(alice)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/topups/" + id).session(bob)).andExpect(status().isNotFound());
    }

    /** The session that existed before the click (login page, CSRF token) is rotated: no fixation into a guest account. */
    @Test void startingAGuestSessionRotatesTheSessionId() throws Exception {
        var session = new MockHttpSession();
        String anonymousId = session.getId();
        mvc.perform(post("/demo/guest").session(session).with(csrf())
                .with(request -> { request.setRequestedSessionId(anonymousId); return request; }))
           .andExpect(redirectedUrl("/wallet"));
        assertThat(session.getId()).isNotEqualTo(anonymousId);
    }

    @Test void guestCreationIsRateLimitedPerClientAndCreatesNothingWhenRefused() throws Exception {
        for (int i = 0; i < 3; i++) startGuest();                         // application-test.yml: 3 per client per hour
        long before = guests();
        mvc.perform(post("/demo/guest").with(csrf())).andExpect(redirectedUrl("/login?busy"));
        assertThat(guests()).isEqualTo(before);
        mvc.perform(get("/login").param("busy", "")).andExpect(content().string(containsString("Too many demo accounts")));
    }

    /** Like every page form, a missing/stale CSRF token sends the visitor back to sign-in, and nothing is created. */
    @Test void guestCreationNeedsACsrfToken() throws Exception {
        long before = guests();
        mvc.perform(post("/demo/guest")).andExpect(redirectedUrl("/login?expired"));
        assertThat(guests()).isEqualTo(before);
    }

    /**
     * A guest's password is a random 256-bit secret nobody ever sees, so bcrypt's work factor (which exists to slow guessing
     * of human-chosen passwords) buys nothing: cost 4 instead of 10, 64x less CPU per sign-up on a 0.1 CPU instance (the
     * 50-user load test timed out on sign-up hashing). Human passwords keep the app's default cost.
     */
    @Test void guestAccountsUseACheapHashForTheirRandomSecretWhileHumanAccountsKeepTheDefaultCost() throws Exception {
        startGuest();
        String guestHash = jdbc.sql("select password_hash from customers where email like 'guest-%' order by created_at desc limit 1").query(String.class).single();
        assertThat(guestHash).startsWith("{bcrypt}$2a$04$");
        String human = UUID.randomUUID() + "@payshield.test";
        registration.register(human, "a-human-chosen-password", Role.CUSTOMER);
        String humanHash = jdbc.sql("select password_hash from customers where email = ?").param(human).query(String.class).single();
        assertThat(humanHash).startsWith("{bcrypt}$2a$10$");
    }

    @Test void theSignInPageOffersTheDemo() throws Exception {
        mvc.perform(get("/login")).andExpect(content().string(containsString("Try the demo")))
           .andExpect(content().string(containsString("simulated")));
    }

    long guests() { return jdbc.sql("select count(*) from customers where email like 'guest-%'").query(Long.class).single(); }
}
