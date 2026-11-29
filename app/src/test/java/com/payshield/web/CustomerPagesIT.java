package com.payshield.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.*;
import jakarta.servlet.RequestDispatcher;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;

class CustomerPagesIT extends IntegrationTestBase {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx;
    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    @Test void walletPageShowsIndianFormattedBalanceFormAndEmptyHistory() throws Exception {
        UUID c = fx.customer("CUSTOMER"); fx.wallet(c, 12_000_000);
        mvc.perform(get("/wallet").with(user(TestUsers.customer(c))))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString("₹1,20,000.00")))
           .andExpect(content().string(containsString("data-testid=\"topup-form\"")))
           .andExpect(content().string(containsString("data-min-paise=\"100\"")))
           .andExpect(content().string(containsString("data-max-paise=\"1000000\"")))
           .andExpect(content().string(containsString("Between ₹1.00 and ₹10,000.00.")))
           .andExpect(content().string(containsString("Payment method: <span>UPI · Simulation</span>")))
           .andExpect(content().string(containsString("No top-ups yet")))
           .andExpect(cspClean());
    }

    @Test void walletHistoryListsLatestTopupsWithAmountIstTimeAndStatus() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 50_000);
        UUID done = fx.intent(c, w, 50_000, "CLOSED");
        fx.attempt(done, w, 50_000, "SUCCEEDED", "CREDITED");
        createdAt(done, Instant.parse("2026-11-27T08:35:00Z"));                // 14:05 IST
        UUID verifying = fx.intent(c, w, 25_000, "PAYING");
        fx.attempt(verifying, w, 25_000, "UNKNOWN", "NOT_CREDITED");
        createdAt(verifying, Instant.parse("2026-11-27T09:00:00Z"));
        UUID stranger = fx.customer("CUSTOMER"); fx.intent(stranger, fx.wallet(stranger, 0), 77_700, "OPEN");

        mvc.perform(get("/wallet").with(user(TestUsers.customer(c))))
           .andExpect(status().isOk())
           .andExpect(content().string(stringContainsInOrder(
               "href=\"/topups/" + verifying + "\"", "₹250.00", "27 Nov 2026, 14:30 IST", "Verifying",
               "href=\"/topups/" + done + "\"", "₹500.00", "27 Nov 2026, 14:05 IST", "Completed")))
           .andExpect(content().string(not(containsString("No top-ups yet"))))
           .andExpect(content().string(not(containsString("₹777.00"))));
    }

    @Test void topupPageShowsPayButtonOnlyWhenPayable() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "OPEN");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(status().isOk()).andExpect(content().string(containsString("data-testid=\"pay-button\"")))
           .andExpect(content().string(containsString("Pay ₹500.00")))
           .andExpect(content().string(not(containsString("data-testid=\"check-status\""))))
           .andExpect(cspClean());
        fx.attempt(i, w, 50_000, "UNKNOWN", "NOT_CREDITED");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(content().string(not(containsString("data-testid=\"pay-button\""))))
           .andExpect(content().string(containsString("Do not retry this top-up yet.")));
    }

    /** Screen 2 shell: loading state first, the pay button lives inside the risk card, bands come from configuration. */
    @Test void payableTopupRendersTheRiskCardShellWithLoadingStateBandsAndTemplates() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "OPEN");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString("data-testid=\"risk-card\"")))
           .andExpect(content().string(containsString("data-medium-from=\"10\"")))
           .andExpect(content().string(containsString("data-high-from=\"30\"")))
           .andExpect(content().string(containsString("Checking payment health")))
           .andExpect(content().string(containsString("id=\"risk-ack\"")))
           .andExpect(content().string(containsString("data-testid=\"recheck-button\"")))
           .andExpect(content().string(containsString("<template id=\"signal-row\">")))
           .andExpect(content().string(containsString("<template id=\"reason-badge\">")))
           .andExpect(content().string(containsString("/js/topup.js")))
           .andExpect(cspClean());
        fx.attempt(i, w, 50_000, "PENDING", "NOT_CREDITED");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(content().string(not(containsString("data-testid=\"risk-card\""))));
    }

    @Test void verifyingTopupOffersStatusCheckAndReferenceAndItsMessageWarnsAgainstRetrying() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "PAYING");
        UUID a = fx.attempt(i, w, 50_000, "UNKNOWN", "NOT_CREDITED");
        String ref = "SIM-" + a.toString().substring(0, 8);
        topupPage(c, i)
           .andExpect(content().string(containsString("data-testid=\"check-status\"")))
           .andExpect(content().string(containsString("Do not retry this top-up yet.")))
           .andExpect(content().string(not(containsString("data-testid=\"hold-banner\""))))   // the message already says it
           .andExpect(content().string(containsString("data-copy=\"" + ref + "\"")))
           .andExpect(content().string(containsString("data-reference=\"" + ref + "\"")))
           .andExpect(content().string(containsString("data-view=\"VERIFYING\"")))
           .andExpect(content().string(containsString("data-poll=\"FAST\"")))
           .andExpect(cspClean());
    }

    /**
     * Initiation timed out: VERIFYING with no provider reference yet. th:attr drops an empty attribute, so the page has
     * NO data-reference; topup.js must treat a missing reference as "" (else every poll reloads the page).
     */
    @Test void verifyingWithoutProviderReferenceRendersNoReferenceAttribute() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "PAYING");
        UUID a = fx.attempt(i, w, 50_000, "UNKNOWN", "NOT_CREDITED");
        jdbc.sql("update payment_attempts set provider_reference = null where id = ?").param(a).update();
        topupPage(c, i)
           .andExpect(content().string(containsString("data-view=\"VERIFYING\"")))
           .andExpect(content().string(containsString("Not assigned yet")))
           .andExpect(content().string(containsString("data-poll=\"FAST\"")))
           .andExpect(content().string(containsString("data-testid=\"check-status\"")))
           .andExpect(content().string(not(containsString("data-reference"))))
           // no copy button for a provider reference that does not exist (the support reference has its own)
           .andExpect(content().string(not(containsString("data-copy=\"null\""))))
           .andExpect(content().string(not(containsString("data-copy=\"SIM-"))));
    }

    @Test void pendingAndPaidCreditPendingOfferStatusCheckWithTheHoldBanner() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0);
        UUID pending = fx.intent(c, w, 50_000, "PAYING");
        fx.attempt(pending, w, 50_000, "PENDING", "NOT_CREDITED");
        UUID crediting = fx.intent(c, w, 50_000, "PAYING");
        fx.attempt(crediting, w, 50_000, "SUCCEEDED", "NOT_CREDITED");
        for (UUID i : new UUID[] {pending, crediting})
            topupPage(c, i)
               .andExpect(content().string(containsString("data-testid=\"check-status\"")))
               .andExpect(content().string(containsString("Don’t pay again for this top-up")))
               .andExpect(content().string(not(containsString("data-testid=\"pay-button\""))))
               .andExpect(content().string(containsString("data-poll=\"FAST\"")));
        topupPage(c, pending).andExpect(content().string(containsString("data-view=\"PENDING\"")));
        topupPage(c, crediting).andExpect(content().string(containsString("data-view=\"PAID_CREDIT_PENDING\"")));
    }

    @Test void underReviewHidesStatusCheckAndShowsTheSupportNote() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "PAYING");
        UUID a = fx.attempt(i, w, 50_000, "UNKNOWN", "NOT_CREDITED");
        jdbc.sql("update payment_attempts set recovery_status = 'ESCALATED' where id = ?").param(a).update();
        topupPage(c, i)
           .andExpect(content().string(containsString("Under review")))
           .andExpect(content().string(not(containsString("data-testid=\"check-status\""))))
           .andExpect(content().string(not(containsString("data-testid=\"pay-button\""))))
           .andExpect(content().string(containsString("Do not pay again for this top-up.")))    // from the status message
           .andExpect(content().string(not(containsString("data-testid=\"hold-banner\""))))
           .andExpect(content().string(containsString("data-poll=\"SLOW\"")))
           .andExpect(content().string(containsString("data-testid=\"support-note\"")))
           .andExpect(content().string(containsString("Never share your UPI PIN or OTP")))          // once, in the guidance
           .andExpect(content().string(not(containsString("never ask for your UPI PIN or OTP"))));
    }

    @Test void resolvedTopupsHideStatusCheckAndBanner() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0);
        UUID failed = fx.intent(c, w, 50_000, "OPEN");
        fx.attempt(failed, w, 50_000, "FAILED", "NOT_CREDITED");
        UUID done = fx.intent(c, w, 50_000, "CLOSED");
        fx.attempt(done, w, 50_000, "SUCCEEDED", "CREDITED");
        for (UUID i : new UUID[] {failed, done})
            topupPage(c, i)
               .andExpect(content().string(not(containsString("data-testid=\"check-status\""))))
               .andExpect(content().string(not(containsString("data-testid=\"hold-banner\""))))
               .andExpect(content().string(containsString("data-poll=\"OFF\"")));
        topupPage(c, failed).andExpect(content().string(containsString("Failed")))
            .andExpect(content().string(containsString("data-testid=\"pay-button\"")));       // a cleanly failed attempt may be retried
        topupPage(c, done).andExpect(content().string(containsString("Completed")))
            .andExpect(content().string(containsString("Wallet credited successfully.")))
            .andExpect(content().string(containsString("data-testid=\"back-to-wallet\"")));
    }

    @Test void expiredTopupOffersANewTopupInsteadOfPay() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "OPEN");
        clock.advance(Duration.ofMinutes(16));
        topupPage(c, i)
           .andExpect(content().string(containsString("data-view=\"EXPIRED\"")))
           .andExpect(content().string(containsString("data-testid=\"new-topup\"")))
           .andExpect(content().string(containsString("Start a new top-up")))
           .andExpect(content().string(not(containsString("data-testid=\"pay-button\""))))
           .andExpect(content().string(not(containsString("data-testid=\"check-status\""))))
           .andExpect(content().string(containsString("data-poll=\"OFF\"")));
    }

    @Test void otherCustomersTopupIs404() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "OPEN");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer()))).andExpect(status().isNotFound());
    }

    @Test void foreignUnknownOrMalformedTopupRendersStyledNotFoundPage() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "OPEN");
        UUID me = fx.customer("CUSTOMER"); fx.wallet(me, 0);
        for (Object id : new Object[] {i, UUID.randomUUID(), "not-a-uuid"})
            styledErrorPage(mvc.perform(get("/topups/{id}", id).with(user(TestUsers.customer(me)))), 404, "We couldn’t find that page");
    }

    @Test void adminCannotOpenWallet() throws Exception {
        mvc.perform(get("/wallet").with(user(TestUsers.admin()))).andExpect(status().isForbidden());
    }

    /** MockMvc does not follow sendError to /error, so the error dispatch Boot performs in a container is replayed here. */
    @Test void bootErrorDispatchRendersStyledTemplates() throws Exception {
        styledErrorPage(errorDispatch(403, TestUsers.admin()), 403, "You don’t have access to this page");
        styledErrorPage(errorDispatch(404, TestUsers.customer()), 404, "We couldn’t find that page");
        styledErrorPage(errorDispatch(500, TestUsers.customer()), 500, "Something went wrong on our side");
        styledErrorPage(errorDispatch(503, TestUsers.customer()), 503, "Something went wrong on our side");
        styledErrorPage(errorDispatch(405, TestUsers.customer()), 405, "We couldn’t complete that request");
    }

    /** The 405 itself; its styled rendering through /error is covered above (MockMvc does not follow sendError). */
    @Test void wrongMethodOnAPageRoute() throws Exception {
        mvc.perform(post("/wallet").with(user(TestUsers.customer())).with(csrf())).andExpect(status().isMethodNotAllowed());
    }

    @Test void signedOutErrorPageOffersSignIn() throws Exception {
        mvc.perform(get("/error").accept(MediaType.TEXT_HTML).requestAttr(RequestDispatcher.ERROR_STATUS_CODE, 404))
           .andExpect(status().isNotFound())
           .andExpect(content().string(containsString("href=\"/login\" data-testid=\"error-home\">Sign in</a>")));
    }

    private ResultActions topupPage(UUID customer, UUID intent) throws Exception {
        return mvc.perform(get("/topups/{id}", intent).with(user(TestUsers.customer(customer)))).andExpect(status().isOk());
    }

    private ResultActions errorDispatch(int status, com.payshield.identity.CustomerPrincipal who) throws Exception {
        return mvc.perform(get("/error").accept(MediaType.TEXT_HTML).with(user(who))
            .requestAttr(RequestDispatcher.ERROR_STATUS_CODE, status).requestAttr(RequestDispatcher.ERROR_REQUEST_URI, "/wallet"));
    }

    private static void styledErrorPage(ResultActions page, int status, String heading) throws Exception {
        page.andExpect(status().is(status))
            .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
            .andExpect(content().string(containsString("/css/app.css")))                // the layout, not whitelabel/JSON
            .andExpect(content().string(containsString(heading)))
            .andExpect(content().string(containsString("data-testid=\"error-home\"")))
            .andExpect(content().string(not(containsString("urn:payshield:problem"))))
            .andExpect(cspClean());
    }

    /** Strict CSP: no style attributes, and every <script> tag loads from a src (no inline code). */
    private static ResultMatcher cspClean() {
        return result -> assertThat(result.getResponse().getContentAsString())
            .doesNotContain("style=\"").doesNotContainPattern("<script(?![^>]*\\ssrc=)");
    }

    /** Screen 3: verified facts, a customer-safe timeline, support reference and no-double-pay guidance. */
    @Test void anUnresolvedPaymentShowsFactsTimelineSupportReferenceAndSafeGuidance() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0);
        UUID i = fx.intent(c, w, 50_000, "PAYING"); UUID a = fx.attempt(i, w, 50_000, "PENDING", "NOT_CREDITED");
        audit("topup_intent", i, "INTENT_CREATED", "2026-11-27T08:35:00Z");
        audit("payment_attempt", a, "ATTEMPT_CREATED", "2026-11-27T08:35:10Z");
        audit("payment_attempt", a, "PROVIDER_DATA_MISMATCH", "2026-11-27T08:35:20Z");
        audit("payment_attempt", a, "INITIATION_ACCEPTED", "2026-11-27T08:35:30Z");
        String supportRef = i.toString().substring(0, 8).toUpperCase();

        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(status().isOk())
           .andExpect(content().string(stringContainsInOrder("Provider status", "Pending", "Wallet credit", "Not added yet", "Support reference", supportRef)))
           .andExpect(content().string(containsString("data-testid=\"timeline\"")))
           .andExpect(content().string(stringContainsInOrder("Top-up created", "14:05", "Payment started", "Escalated to our support team",
                                                            "Payment request accepted by the provider", "14:05")))
           .andExpect(content().string(not(containsString("PROVIDER_DATA_MISMATCH"))))
           .andExpect(content().string(containsString("data-testid=\"guidance\"")))
           .andExpect(content().string(containsString("data-testid=\"hold-banner\"")))       // PENDING: the message doesn't say it
           .andExpect(content().string(containsString("UPI PIN or OTP")))
           .andExpect(cspClean());
    }

    @Test void aReadyToPayTopupHasNoTimelineOrGuidanceYet() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID i = fx.intent(c, fx.wallet(c, 0), 50_000, "OPEN");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(content().string(not(containsString("data-testid=\"timeline\""))))
           .andExpect(content().string(not(containsString("data-testid=\"guidance\""))));
    }

    private void audit(String type, UUID id, String action, String at) {
        jdbc.sql("insert into audit_events(entity_type,entity_id,actor,action,occurred_at) values (?,?,'system',?,?)")
            .params(type, id, action, Timestamp.from(Instant.parse(at))).update();
    }

    private void createdAt(UUID intent, Instant at) {
        jdbc.sql("update topup_intents set created_at = ? where id = ?").params(Timestamp.from(at), intent).update();
    }
}
