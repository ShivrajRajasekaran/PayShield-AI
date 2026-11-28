package com.payshield.web;

import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.*;
import jakarta.servlet.RequestDispatcher;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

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
           .andExpect(content().string(containsString("Payment method: UPI")))
           .andExpect(content().string(containsString("No top-ups yet")))
           .andExpect(content().string(not(containsString("<script>"))))       // CSP: no inline scripts
           .andExpect(content().string(not(containsString("style=\""))));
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
           .andExpect(content().string(not(containsString("style=\""))));
        fx.attempt(i, w, 50_000, "UNKNOWN", "NOT_CREDITED");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(content().string(not(containsString("data-testid=\"pay-button\""))))
           .andExpect(content().string(containsString("Do not retry this top-up yet.")));
    }

    @Test void verifyingTopupOffersStatusCheckReferenceAndDoNotPayAgainBanner() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "PAYING");
        UUID a = fx.attempt(i, w, 50_000, "UNKNOWN", "NOT_CREDITED");
        topupPage(c, i)
           .andExpect(content().string(containsString("data-testid=\"check-status\"")))
           .andExpect(content().string(containsString("Do not pay again for this top-up until the status is verified.")))
           .andExpect(content().string(containsString("data-copy=\"SIM-" + a.toString().substring(0, 8) + "\"")))
           .andExpect(content().string(containsString("data-view=\"VERIFYING\"")))
           .andExpect(content().string(containsString("data-poll=\"true\"")));
    }

    @Test void underReviewHidesStatusCheckButKeepsBannerAndSupportNote() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "PAYING");
        UUID a = fx.attempt(i, w, 50_000, "UNKNOWN", "NOT_CREDITED");
        jdbc.sql("update payment_attempts set recovery_status = 'ESCALATED' where id = ?").param(a).update();
        topupPage(c, i)
           .andExpect(content().string(containsString("Under review")))
           .andExpect(content().string(not(containsString("data-testid=\"check-status\""))))
           .andExpect(content().string(not(containsString("data-testid=\"pay-button\""))))
           .andExpect(content().string(containsString("Do not pay again for this top-up until the status is verified.")))
           .andExpect(content().string(containsString("data-testid=\"support-note\"")))
           .andExpect(content().string(containsString("never ask for your UPI PIN or OTP")));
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
               .andExpect(content().string(not(containsString("Do not pay again for this top-up"))))
               .andExpect(content().string(containsString("data-poll=\"false\"")));
        topupPage(c, failed).andExpect(content().string(containsString("Failed")))
            .andExpect(content().string(containsString("data-testid=\"pay-button\"")));       // a cleanly failed attempt may be retried
        topupPage(c, done).andExpect(content().string(containsString("Completed")))
            .andExpect(content().string(containsString("Wallet credited successfully.")));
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
            .andExpect(content().string(not(containsString("style=\""))));
    }

    private void createdAt(UUID intent, Instant at) {
        jdbc.sql("update topup_intents set created_at = ? where id = ?").params(Timestamp.from(at), intent).update();
    }
}
