package com.payshield.wallet;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.*;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

class WalletApiIT extends IntegrationTestBase {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx;
    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    @Test void returnsOwnBalanceAsPaiseDecimalAndFormatted() throws Exception {
        UUID c = fx.customer("CUSTOMER"); fx.wallet(c, 12_000_000);
        mvc.perform(get("/api/v1/wallet").with(user(TestUsers.customer(c))))
           .andExpect(status().isOk())
           .andExpect(jsonPath("$.balancePaise").value(12_000_000))
           .andExpect(jsonPath("$.balance").value(120000.00))
           .andExpect(jsonPath("$.balanceFormatted").value("₹1,20,000.00"))
           .andExpect(content().string(containsString("\"balance\":120000.00")));             // scale survives on the wire
    }

    @Test void entriesArePaginatedNewestFirstAndCapped() throws Exception {
        var g = fx.succeededUncredited(50_000);
        jdbc.sql("insert into wallet_entries(id,wallet_id,attempt_id,entry_type,amount_paise,balance_after_paise) values (?,?,?,'CREDIT',50000,50000)")
            .params(UUID.randomUUID(), g.walletId(), g.attemptId()).update();
        mvc.perform(get("/api/v1/wallet/entries?size=500").with(user(TestUsers.customer(g.customerId()))))
           .andExpect(status().isOk())
           .andExpect(jsonPath("$.items.length()").value(1))
           .andExpect(jsonPath("$.items[0].type").value("CREDIT"))
           .andExpect(jsonPath("$.items[0].amountFormatted").value("₹500.00"))
           .andExpect(jsonPath("$.size").value(100));
    }

    @Test void customerWithoutWalletGets404Problem() throws Exception {
        mvc.perform(get("/api/v1/wallet").with(user(TestUsers.customer())))
           .andExpect(status().isNotFound())
           .andExpect(jsonPath("$.code").value("NOT_FOUND"))
           .andExpect(jsonPath("$.type").value("urn:payshield:problem:NOT_FOUND"));
    }

    @Test void entriesAreNewestFirstAcrossPages() throws Exception {
        var g = fx.succeededUncredited(50_000);
        entry(g, "CREDIT", 50_000, Instant.parse("2026-01-01T10:00:00Z"));
        entry(g, "REVERSAL", 0, Instant.parse("2026-01-01T11:00:00Z"));
        var me = user(TestUsers.customer(g.customerId()));
        mvc.perform(get("/api/v1/wallet/entries?size=1").with(me))
           .andExpect(jsonPath("$.items[0].type").value("REVERSAL")).andExpect(jsonPath("$.page").value(0))
           .andExpect(jsonPath("$.hasNext").value(true));
        mvc.perform(get("/api/v1/wallet/entries?size=1&page=1").with(me))
           .andExpect(jsonPath("$.items[0].type").value("CREDIT")).andExpect(jsonPath("$.items[0].balanceAfterPaise").value(50_000))
           .andExpect(jsonPath("$.hasNext").value(false));
    }

    @Test void sameInstantEntriesTieBreakById() throws Exception {
        var g = fx.succeededUncredited(50_000);
        var at = Instant.parse("2026-01-01T10:00:00Z");
        entry(UUID.fromString("ffffffff-0000-4000-8000-000000000000"), g, "REVERSAL", 0, at);
        entry(UUID.fromString("00000000-0000-4000-8000-000000000000"), g, "CREDIT", 50_000, at);
        mvc.perform(get("/api/v1/wallet/entries").with(user(TestUsers.customer(g.customerId()))))
           .andExpect(jsonPath("$.items[0].type").value("CREDIT")).andExpect(jsonPath("$.items[1].type").value("REVERSAL"));
    }

    /** offset = page * size beyond int range: Spring Data would throw (500); past-the-end pages are simply empty. */
    @Test void pageBeyondIntOffsetIsEmptyNot500() throws Exception {
        var g = fx.succeededUncredited(50_000);
        entry(g, "CREDIT", 50_000, Instant.parse("2026-01-01T10:00:00Z"));
        mvc.perform(get("/api/v1/wallet/entries?page=21474837&size=100").with(user(TestUsers.customer(g.customerId()))))
           .andExpect(status().isOk())
           .andExpect(jsonPath("$.items.length()").value(0)).andExpect(jsonPath("$.page").value(21474837))
           .andExpect(jsonPath("$.size").value(100)).andExpect(jsonPath("$.hasNext").value(false));
    }

    @Test void outOfRangePagingIsNormalised() throws Exception {
        var g = fx.succeededUncredited(50_000);
        entry(g, "CREDIT", 50_000, Instant.parse("2026-01-01T10:00:00Z"));
        mvc.perform(get("/api/v1/wallet/entries?page=-5&size=0").with(user(TestUsers.customer(g.customerId()))))
           .andExpect(status().isOk())
           .andExpect(jsonPath("$.page").value(0)).andExpect(jsonPath("$.size").value(1)).andExpect(jsonPath("$.items.length()").value(1));
    }

    @Test void nonNumericPagingIs400Problem() throws Exception {
        var c = fx.customer("CUSTOMER"); fx.wallet(c, 0);
        for (var query : new String[] {"page=abc", "size=1e3", "size=99999999999"})
            expectProblem(mvc.perform(get("/api/v1/wallet/entries?" + query).with(user(TestUsers.customer(c)))), 400, "VALIDATION_FAILED");
    }

    @Test void walletIsResolvedFromPrincipalNeverFromParameters() throws Exception {
        var victim = fx.succeededUncredited(50_000);
        entry(victim, "CREDIT", 50_000, Instant.parse("2026-01-01T10:00:00Z"));
        var attacker = fx.customer("CUSTOMER"); var attackerWallet = fx.wallet(attacker, 7);
        var asAttacker = user(TestUsers.customer(attacker));
        var spoof = "?customerId=" + victim.customerId() + "&walletId=" + victim.walletId();
        mvc.perform(get("/api/v1/wallet" + spoof).with(asAttacker))
           .andExpect(jsonPath("$.walletId").value(attackerWallet.toString())).andExpect(jsonPath("$.balancePaise").value(7));
        mvc.perform(get("/api/v1/wallet/entries" + spoof).with(asAttacker))
           .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test void unknownApiPathIs404ProblemNot500() throws Exception {
        expectProblem(mvc.perform(get("/api/v1/wallet/nope").with(user(TestUsers.customer()))), 404, "NOT_FOUND");
    }

    /** "Is this the API?" is decided on the decoded path, as routing and security do: %61 is 'a'. */
    @Test void percentEncodedUnknownApiPathIs404Problem() throws Exception {
        expectProblem(mvc.perform(get(URI.create("/%61pi/v1/nope")).with(user(TestUsers.customer()))), 404, "NOT_FOUND");
    }

    @Test void unknownPagePathKeepsDefaultErrorHandling() throws Exception {
        mvc.perform(get("/wallet/nope").with(user(TestUsers.customer()))).andExpect(status().isNotFound()).andExpect(content().string(""));
    }

    @Test void wrongMethodOnExistingEndpointIs405Problem() throws Exception {
        expectProblem(mvc.perform(post("/api/v1/wallet").with(user(TestUsers.customer())).with(csrf())), 405, "METHOD_NOT_ALLOWED")
            .andExpect(header().string("Allow", containsString("GET")));
    }

    private void entry(Fixtures.Graph g, String type, long balanceAfter, Instant at) { entry(UUID.randomUUID(), g, type, balanceAfter, at); }

    private void entry(UUID id, Fixtures.Graph g, String type, long balanceAfter, Instant at) {
        jdbc.sql("insert into wallet_entries(id,wallet_id,attempt_id,entry_type,amount_paise,balance_after_paise,created_at) values (?,?,?,?,50000,?,?)")
            .params(id, g.walletId(), g.attemptId(), type, balanceAfter, Timestamp.from(at)).update();
    }

    /** Our ProblemDetail shape, and nothing that looks like a stack trace or framework class name. */
    private static ResultActions expectProblem(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status))
              .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
              .andExpect(jsonPath("$.status").value(status))
              .andExpect(jsonPath("$.type").value("urn:payshield:problem:" + code))
              .andExpect(jsonPath("$.code").value(code))
              .andExpect(content().string(not(containsString("Exception"))))
              .andExpect(content().string(not(containsString("org."))));
    }
}
