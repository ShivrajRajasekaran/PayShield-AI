package com.payshield.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.payshield.support.Fixtures;
import com.payshield.support.IntegrationTestBase;
import com.payshield.support.TestWebhooks;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

class WebhookIT extends IntegrationTestBase {
    static final String SECRET = "whsec_test_primary_00000000000000000", NEXT = "whsec_test_next_000000000000000000";
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx; Fixtures.Graph g; String ref;

    @BeforeEach void setUp() {
        fx = new Fixtures(jdbc);
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        g = new Fixtures.Graph(c, w, i, fx.attempt(i, w, 50_000, "PENDING", "NOT_CREDITED"));
        ref = attemptColumn("provider_reference");
    }

    /** The simulator's WebhookEvent JSON shape. Event ids are unique per test run: the database is shared. */
    String event(String eventId, String status, long amount, String recovery) {
        return """
            {"eventId":"%s","type":"payment.%s","occurredAt":"%s","data":{"providerReference":"%s","merchantReference":"%s","amountPaise":%d,"currency":"INR","status":"%s","recovery":"%s"}}"""
            .formatted(eventId, status.toLowerCase(), clock.instant(), ref, g.attemptId(), amount, status, recovery);
    }
    String event(String eventId, String status) { return event(eventId, status, 50_000, "NONE"); }
    static String id(String prefix) { return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16); }

    ResultActions deliver(String body, String secret, long t) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return mvc.perform(post("/api/v1/webhooks/simupi").contentType(MediaType.APPLICATION_JSON).content(bytes)
            .header("PayShield-Signature", TestWebhooks.sign(secret, t, bytes)));                 // no session, no CSRF token
    }
    ResultActions deliver(String body) throws Exception { return deliver(body, SECRET, clock.instant().getEpochSecond()); }

    String attemptColumn(String column) {
        return jdbc.sql("select " + column + "::text from payment_attempts where id = ?").param(g.attemptId()).query(String.class).single();
    }
    String eventColumn(String eventId, String column) {
        var rows = jdbc.sql("select " + column + "::text from provider_events where provider = 'simupi' and event_id = ?").param(eventId)
            .query((rs, i) -> rs.getString(1)).list();
        assertThat(rows).hasSize(1);
        return rows.getFirst();                                                    // may be NULL
    }
    int count(String sql, Object... args) { return jdbc.sql(sql).params(args).query(Integer.class).single(); }
    int rejections(String reason) { return count("select count(*) from webhook_rejections where reason = ?", reason); }

    @Autowired WebhookRejections rejectionStore;

    /** Unauthenticated spam must not grow storage without limit: refused deliveries are kept for the retention window only. */
    @Test void refusedDeliveriesArePurgedAfterTheRetentionWindow() {
        String old = "a".repeat(64), fresh = "b".repeat(64);
        var retention = java.time.Duration.ofDays(7);
        rejectionStore.record("simupi", "SIGNATURE_MISMATCH", old, clock.instant().minus(retention).minusSeconds(1));
        rejectionStore.record("simupi", "SIGNATURE_MISMATCH", fresh, clock.instant().minus(retention).plusSeconds(60));
        rejectionStore.purgeExpired();
        assertThat(count("select count(*) from webhook_rejections where payload_hash = ?", old)).isZero();
        assertThat(count("select count(*) from webhook_rejections where payload_hash = ?", fresh)).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------- authentication

    @Test void aSignedSuccessIsStoredThenCreditsOnceWithoutSessionOrCsrf() throws Exception {
        String e = id("evt_ok");
        deliver(event(e, "SUCCEEDED")).andExpect(status().isOk());
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isEqualTo(50_000);
        assertThat(eventColumn(e, "processing_status")).isEqualTo("PROCESSED");
        assertThat(eventColumn(e, "attempt_id")).isEqualTo(g.attemptId().toString());
        assertThat(eventColumn(e, "payload_hash")).matches("[0-9a-f]{64}");
        assertThat(eventColumn(e, "claimed_until")).isNull();
        // the confirmation is timed: the risk feature "confirmation delay" reads provider_verified_at
        assertThat(attemptColumn("provider_verified_at")).isNotNull();
    }

    @Test void theNextSecretIsAcceptedDuringRotation() throws Exception {
        deliver(event(id("evt_rot"), "SUCCEEDED"), NEXT, clock.instant().getEpochSecond()).andExpect(status().isOk());
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
    }

    @Test void aBadSignatureIs401AndNeverReachesTheInbox() throws Exception {
        String e = id("evt_bad"); int before = rejections("SIGNATURE_MISMATCH");
        deliver(event(e, "SUCCEEDED"), "whsec_wrong_wrong_wrong_wrong_wrong_00", clock.instant().getEpochSecond())
            .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        assertThat(count("select count(*) from provider_events where event_id = ?", e)).isZero();   // a forgery cannot squat the id
        assertThat(rejections("SIGNATURE_MISMATCH")).isEqualTo(before + 1);
        assertThat(fx.balance(g.walletId())).isZero();
    }

    @Test void aMissingSignatureIs401() throws Exception {
        mvc.perform(post("/api/v1/webhooks/simupi").contentType(MediaType.APPLICATION_JSON).content(event(id("evt_nosig"), "SUCCEEDED")))
            .andExpect(status().isUnauthorized());
        assertThat(fx.balance(g.walletId())).isZero();
    }

    @Test void aReplayedDeliveryOutsideTheWindowIs401EvenWithAValidMac() throws Exception {
        int before = rejections("STALE_TIMESTAMP");
        deliver(event(id("evt_old"), "SUCCEEDED"), SECRET, clock.instant().getEpochSecond() - 301).andExpect(status().isUnauthorized());
        assertThat(rejections("STALE_TIMESTAMP")).isEqualTo(before + 1);
        assertThat(fx.balance(g.walletId())).isZero();
    }

    @Test void aReplayInsideTheWindowIsAbsorbedByTheInbox() throws Exception {
        String body = event(id("evt_rep"), "SUCCEEDED"); long t = clock.instant().getEpochSecond();
        deliver(body, SECRET, t).andExpect(status().isOk());
        deliver(body, SECRET, t).andExpect(status().isOk());                       // byte-identical replay, same signature
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isEqualTo(50_000);
    }

    // --------------------------------------------------------------------------------------------- dedupe

    @Test void concurrentDuplicateDeliveriesAreStoredOnceAndCreditOnce() throws Exception {
        String e = id("evt_dup"), body = event(e, "SUCCEEDED");
        var start = new CountDownLatch(1);
        List<Future<Integer>> codes = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) codes.add(pool.submit(() -> { start.await(); return deliver(body).andReturn().getResponse().getStatus(); }));
            start.countDown();
        }
        for (var c : codes) assertThat(c.get()).isEqualTo(200);
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isEqualTo(50_000);
        assertThat(count("select count(*) from provider_events where event_id = ?", e)).isEqualTo(1);
        assertThat(eventColumn(e, "delivery_count")).isEqualTo("8");
        assertThat(eventColumn(e, "processing_status")).isEqualTo("PROCESSED");
    }

    @Test void anEventIdReusedWithADifferentPayloadIsRefusedAndNotApplied() throws Exception {
        String e = id("evt_reuse"); int before = rejections("EVENT_ID_REUSED");
        deliver(event(e, "PENDING")).andExpect(status().isOk());
        deliver(event(e, "SUCCEEDED")).andExpect(status().isOk());                 // 2xx: a retry would not fix it
        assertThat(attemptColumn("provider_status")).isEqualTo("PENDING");
        assertThat(rejections("EVENT_ID_REUSED")).isEqualTo(before + 1);
        assertThat(fx.balance(g.walletId())).isZero();
    }

    @Test void aFailedEventIsReprocessedWhenTheProviderRetries() throws Exception {
        String e = id("evt_retry"), body = event(e, "SUCCEEDED");
        storeEvent(e, body, "FAILED", null);
        deliver(body).andExpect(status().isOk());
        assertThat(eventColumn(e, "processing_status")).isEqualTo("PROCESSED");
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
    }

    @Test void anEventLeftReceivedByACrashIsReprocessedOnlyAfterItsClaimLapses() throws Exception {
        String e = id("evt_crash"), body = event(e, "SUCCEEDED");
        storeEvent(e, body, "RECEIVED", clock.instant().plusSeconds(20));      // another node is (or was) processing it
        deliver(body).andExpect(status().isOk());
        assertThat(eventColumn(e, "processing_status")).isEqualTo("RECEIVED");
        assertThat(fx.balance(g.walletId())).isZero();
        clock.advance(java.time.Duration.ofSeconds(31));
        deliver(body).andExpect(status().isOk());
        assertThat(eventColumn(e, "processing_status")).isEqualTo("PROCESSED");
        assertThat(fx.balance(g.walletId())).isEqualTo(50_000);
    }

    void storeEvent(String eventId, String body, String status, java.time.Instant claimedUntil) {
        jdbc.sql("""
            insert into provider_events(id,provider,event_id,attempt_id,event_type,received_at,payload_hash,processing_status,claimed_until)
            values (?,'simupi',?,?,'payment.succeeded',?,?,?,?)""")
            .params(UUID.randomUUID(), eventId, g.attemptId(), Timestamp.from(clock.instant()),
                    com.payshield.payment.IdempotencyKeys.sha256Bytes(body.getBytes(StandardCharsets.UTF_8)), status,
                    claimedUntil == null ? null : Timestamp.from(claimedUntil))
            .update();
    }

    // ------------------------------------------------------------------------------------ verified-evidence rules

    @Test void anAmountMismatchIsQuarantinedAndEscalatedWithoutCredit() throws Exception {
        String e = id("evt_mis");
        deliver(event(e, "SUCCEEDED", 50_100, "NONE")).andExpect(status().isOk());
        assertThat(eventColumn(e, "processing_status")).isEqualTo("QUARANTINED");
        assertThat(attemptColumn("recovery_status")).isEqualTo("ESCALATED");
        assertThat(fx.balance(g.walletId())).isZero();
    }

    @Test void anOutOfOrderPendingCannotDowngradeAVerifiedSuccess() throws Exception {
        deliver(event(id("evt_s"), "SUCCEEDED"));
        String p = id("evt_p");
        deliver(event(p, "PENDING")).andExpect(status().isOk());
        assertThat(attemptColumn("provider_status") + "/" + attemptColumn("wallet_status")).isEqualTo("SUCCEEDED/CREDITED");
        assertThat(eventColumn(p, "processing_status")).isEqualTo("IGNORED");
        assertThat(eventColumn(p, "processing_note")).isEqualTo("REJECTED_REGRESSION");
    }

    @Test void aContradictoryTerminalEscalatesWithoutFlippingAndTheCustomerSeesUnderReview() throws Exception {
        deliver(event(id("evt_s"), "SUCCEEDED"));
        deliver(event(id("evt_f"), "FAILED")).andExpect(status().isOk());
        assertThat(attemptColumn("provider_status") + "/" + attemptColumn("wallet_status") + "/" + attemptColumn("recovery_status"))
            .isEqualTo("SUCCEEDED/CREDITED/ESCALATED");
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(customerView()).isEqualTo("UNDER_REVIEW");                     // never "Completed" while disputed
    }

    /** Task 3.4: a signed reversal of a credited payment posts one compensating entry; the customer sees Reversed. */
    @Test void reversalEvidenceForACreditedPaymentCompensatesTheCreditOnce() throws Exception {
        deliver(event(id("evt_s"), "SUCCEEDED"));
        String body = event(id("evt_rev"), "SUCCEEDED", 50_000, "REVERSED");
        deliver(body).andExpect(status().isOk());
        deliver(body).andExpect(status().isOk());                                  // a redelivery changes nothing
        assertThat(attemptColumn("wallet_status") + "/" + attemptColumn("recovery_status")).isEqualTo("REVERSED/REVERSED");
        assertThat(fx.entries(g.attemptId(), "REVERSAL")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isZero();
        assertThat(customerView()).isEqualTo("REVERSED");
    }

    String customerView() throws Exception {
        String json = mvc.perform(get("/api/v1/topups/{id}", g.intentId())
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(
                    com.payshield.support.TestUsers.customer(g.customerId()))))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.read(json, "$.view");
    }

    @Test void anUnknownMerchantReferenceIsQuarantinedWithoutAnAttempt() throws Exception {
        String e = id("evt_unk");
        deliver(event(e, "SUCCEEDED").replace(g.attemptId().toString(), UUID.randomUUID().toString())).andExpect(status().isOk());
        assertThat(eventColumn(e, "processing_status")).isEqualTo("QUARANTINED");
        assertThat(eventColumn(e, "processing_note")).isEqualTo("UNKNOWN_MERCHANT_REFERENCE");
        assertThat(eventColumn(e, "attempt_id")).isNull();
    }

    @Test void anUnrecognisedRecoveryValueIsQuarantinedAndTouchesNothing() throws Exception {
        String e = id("evt_rcv");
        deliver(event(e, "SUCCEEDED", 50_000, "CHARGEBACK")).andExpect(status().isOk());
        assertThat(eventColumn(e, "processing_status")).isEqualTo("QUARANTINED");
        assertThat(eventColumn(e, "processing_note")).isEqualTo("UNKNOWN_RECOVERY");
        assertThat(attemptColumn("provider_status")).isEqualTo("PENDING");
        assertThat(fx.balance(g.walletId())).isZero();
    }

    // ------------------------------------------------------------------------------------------ input limits

    @Test void signedButMalformedJsonIs400AndNotStored() throws Exception {
        int before = rejections("MALFORMED");
        deliver("{\"eventId\":\"evt_x\",\"type\":").andExpect(status().isBadRequest());
        deliver("{\"eventId\":\"bad id!\",\"type\":\"payment.succeeded\",\"data\":{}}").andExpect(status().isBadRequest());
        // money is integer paise: a fractional amount is malformed, never truncated
        deliver(event(id("evt_frac"), "SUCCEEDED").replace("\"amountPaise\":50000", "\"amountPaise\":50000.5")).andExpect(status().isBadRequest());
        assertThat(rejections("MALFORMED")).isEqualTo(before + 3);
        assertThat(fx.balance(g.walletId())).isZero();
    }

    @Test void anOversizedBodyIs413BeforeAnyVerification() throws Exception {
        String big = "{\"pad\":\"" + "x".repeat(70_000) + "\"}";
        deliver(big).andExpect(status().isContentTooLarge());
    }

    @Test void anUnknownProviderIs404() throws Exception {
        mvc.perform(post("/api/v1/webhooks/othercorp").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());
    }
}
