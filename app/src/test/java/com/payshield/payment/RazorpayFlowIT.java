package com.payshield.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.payshield.payment.provider.razorpay.RazorpaySignaturesTestAccess;
import com.payshield.support.TestUsers;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Razorpay end to end, with Razorpay's API played by WireMock: Pay creates an order, Checkout details are served, the
 * browser's callback and signed webhooks are TRIGGERS that make the app ask Razorpay, and only captured money is credited,
 * exactly once. Own Spring context (Razorpay on, default provider razorpay).
 */
@ExtendWith(OutputCaptureExtension.class)
@Timeout(60)
@TestPropertySource(properties = {
    "payshield.provider.razorpay.enabled=true", "payshield.provider.default=razorpay",
    "payshield.provider.razorpay.key-id=" + RazorpayFlowIT.KEY_ID, "payshield.provider.razorpay.key-secret=" + RazorpayFlowIT.KEY_SECRET,
    "payshield.provider.razorpay.webhook-secret=" + RazorpayFlowIT.WEBHOOK_SECRET})
class RazorpayFlowIT extends PaymentApiTestSupport {
    static final String KEY_ID = "rzp_test_PayShieldIT01", KEY_SECRET = "it_key_secret_000000000000", WEBHOOK_SECRET = "it_webhook_secret_0000000000";

    @DynamicPropertySource static void razorpay(DynamicPropertyRegistry r) { r.add("payshield.provider.razorpay.base-url", PROVIDER::baseUrl); }

    @AfterEach void neverLogsSecrets(CapturedOutput out) {
        assertThat(out.getAll()).doesNotContain(KEY_SECRET).doesNotContain(WEBHOOK_SECRET).doesNotContain("Basic ")
            .doesNotContain("must not run inside a transaction");
    }

    // ------------------------------------------------------------------------------------------------ Razorpay stubs
    /** Order creation echoing amount, currency and receipt, with a fresh order id. */
    static void stubCreateOrder() {
        PROVIDER.stubFor(WireMock.post("/v1/orders").willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
            .withTransformers("response-template")
            .withBody("{\"id\":\"order_{{randomValue length=14 type='ALPHANUMERIC'}}\",\"entity\":\"order\",\"amount\":{{jsonPath request.body '$.amount'}},"
                + "\"currency\":\"{{jsonPath request.body '$.currency'}}\",\"receipt\":\"{{jsonPath request.body '$.receipt'}}\",\"status\":\"created\",\"created_at\":1}")));
    }

    void stubOrder(String orderId, String receipt, long paise, String... paymentStatuses) {
        long created = clock.instant().getEpochSecond();
        PROVIDER.stubFor(WireMock.get("/v1/orders/" + orderId).willReturn(okJson("{\"id\":\"" + orderId + "\",\"amount\":" + paise
            + ",\"currency\":\"INR\",\"receipt\":\"" + receipt + "\",\"status\":\"attempted\",\"created_at\":" + created + "}")));
        var items = new StringBuilder();
        for (int i = 0; i < paymentStatuses.length; i++)
            items.append(i == 0 ? "" : ",").append("{\"id\":\"pay_IT").append(i).append("\",\"status\":\"").append(paymentStatuses[i])
                 .append("\",\"amount\":").append(paise).append(",\"currency\":\"INR\",\"order_id\":\"").append(orderId).append("\"}");
        PROVIDER.stubFor(WireMock.get("/v1/orders/" + orderId + "/payments")
            .willReturn(okJson("{\"entity\":\"collection\",\"count\":" + paymentStatuses.length + ",\"items\":[" + items + "]}")));
    }

    record Paid(String intent, String attempt, String orderId) {}

    Paid payWithRazorpay(long paise) throws Exception {
        stubCreateOrder();
        String intent = createIntent(paise);
        pay(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("PENDING")).andExpect(jsonPath("$.attempt.provider").value("razorpay"));
        String attempt = attemptId(intent);
        return new Paid(intent, attempt, attemptColumn(attempt, "provider_reference"));
    }

    ResultActions checkout(String intent) throws Exception {
        return mvc.perform(get("/api/v1/topups/{id}/checkout", intent).with(user(TestUsers.customer(customer))));
    }

    ResultActions confirm(String intent, String orderId, String paymentId, String signature) throws Exception {
        return mvc.perform(post("/api/v1/topups/{id}/checkout/confirm", intent).with(user(TestUsers.customer(customer))).with(csrf())
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"razorpayPaymentId\":\"" + paymentId + "\",\"razorpayOrderId\":\"" + orderId + "\",\"razorpaySignature\":\"" + signature + "\"}"));
    }

    ResultActions webhook(String eventId, String body, String signature) throws Exception {
        var req = post("/api/v1/webhooks/razorpay").contentType(MediaType.APPLICATION_JSON).content(body.getBytes(UTF_8)).header("x-razorpay-event-id", eventId);
        if (signature != null) req.header("X-Razorpay-Signature", signature);
        return mvc.perform(req);
    }

    static String capturedEvent(String orderId) {
        return "{\"entity\":\"event\",\"event\":\"payment.captured\",\"contains\":[\"payment\"],\"payload\":{\"payment\":{\"entity\":"
            + "{\"id\":\"pay_IT0\",\"order_id\":\"" + orderId + "\",\"status\":\"captured\",\"amount\":50000,\"currency\":\"INR\"}}},\"created_at\":1}";
    }

    static String sign(String secret, String message) { return RazorpaySignaturesTestAccess.hmacHex(secret, message.getBytes(UTF_8)); }

    // ------------------------------------------------------------------------------------------------------- tests
    @Test void payCreatesAnOrderAndCheckoutGetsOnlyThePublicKeyAndThatOrder() throws Exception {
        var p = payWithRazorpay(50_000);
        assertThat(p.orderId()).startsWith("order_");
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/v1/orders"))
            .withHeader("Authorization", equalTo("Basic " + java.util.Base64.getEncoder().encodeToString((KEY_ID + ":" + KEY_SECRET).getBytes(UTF_8))))
            .withRequestBody(matchingJsonPath("$.amount", equalTo("50000"))).withRequestBody(matchingJsonPath("$.receipt", equalTo(p.attempt()))));
        checkout(p.intent()).andExpect(status().isOk())
            .andExpect(jsonPath("$.keyId").value(KEY_ID)).andExpect(jsonPath("$.orderId").value(p.orderId()))
            .andExpect(jsonPath("$.amountPaise").value(50_000)).andExpect(jsonPath("$.testMode").value(true))
            .andExpect(content().string(not(containsString(KEY_SECRET))));
        assertThat(fx.balance(wallet)).isZero();                                 // an order is not money
    }

    @Test void checkoutIsOwnerOnly() throws Exception {
        var p = payWithRazorpay(50_000);
        UUID stranger = fx.customer("CUSTOMER");
        mvc.perform(get("/api/v1/topups/{id}/checkout", p.intent()).with(user(TestUsers.customer(stranger)))).andExpect(status().isNotFound());
    }

    @Test void validCheckoutCallbackCreditsOnlyAfterRazorpaySaysCaptured() throws Exception {
        var p = payWithRazorpay(50_000);
        stubOrder(p.orderId(), p.attempt(), 50_000, "captured");
        confirm(p.intent(), p.orderId(), "pay_IT0", sign(KEY_SECRET, p.orderId() + "|pay_IT0"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.view").value("COMPLETED"));
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(p.attempt()), "CREDIT")).isEqualTo(1);
        checkout(p.intent()).andExpect(status().isNotFound());                  // nothing left to pay
    }

    @Test void aValidSignatureIsNotEnoughWhileRazorpayOnlyHasAnAuthorization() throws Exception {
        var p = payWithRazorpay(50_000);
        stubOrder(p.orderId(), p.attempt(), 50_000, "authorized");
        confirm(p.intent(), p.orderId(), "pay_IT0", sign(KEY_SECRET, p.orderId() + "|pay_IT0"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.view").value("PENDING"));
        assertThat(fx.balance(wallet)).isZero();
    }

    @Test void forgedOrMismatchedCheckoutCallbacksAreRefusedWithoutAskingRazorpay() throws Exception {
        var p = payWithRazorpay(50_000);
        stubOrder(p.orderId(), p.attempt(), 50_000, "captured");
        confirm(p.intent(), p.orderId(), "pay_IT0", sign("some_other_secret_000000", p.orderId() + "|pay_IT0"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CHECKOUT_INVALID"));
        confirm(p.intent(), "order_SOMEONEELSES1", "pay_IT0", sign(KEY_SECRET, "order_SOMEONEELSES1|pay_IT0"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CHECKOUT_INVALID"));
        PROVIDER.verify(0, getRequestedFor(urlPathMatching("/v1/orders/.*")));
        assertThat(fx.balance(wallet)).isZero();
    }

    @Test void signedWebhookCreditsOnceAndDuplicatesAreHarmless() throws Exception {
        var p = payWithRazorpay(50_000);
        stubOrder(p.orderId(), p.attempt(), 50_000, "captured");
        String body = capturedEvent(p.orderId());
        webhook("evt_IT_1", body, sign(WEBHOOK_SECRET, body)).andExpect(status().isOk());
        webhook("evt_IT_1", body, sign(WEBHOOK_SECRET, body)).andExpect(status().isOk());        // Razorpay redelivers
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(p.attempt()), "CREDIT")).isEqualTo(1);
        assertThat(jdbc.sql("select processing_status from provider_events where provider = 'razorpay' and event_id = 'evt_IT_1'")
            .query(String.class).single()).isEqualTo("PROCESSED");
        // order.paid for the same order: a different event, same truth: still one credit
        String paid = "{\"event\":\"order.paid\",\"payload\":{\"order\":{\"entity\":{\"id\":\"" + p.orderId() + "\"}}},\"created_at\":2}";
        webhook("evt_IT_2", paid, sign(WEBHOOK_SECRET, paid)).andExpect(status().isOk());
        assertThat(fx.entries(UUID.fromString(p.attempt()), "CREDIT")).isEqualTo(1);
    }

    @Test void unsignedOrWronglySignedWebhooksAreRefusedAndChangeNothing() throws Exception {
        var p = payWithRazorpay(50_000);
        stubOrder(p.orderId(), p.attempt(), 50_000, "captured");
        String body = capturedEvent(p.orderId());
        webhook("evt_IT_3", body, null).andExpect(status().isUnauthorized());
        webhook("evt_IT_3", body, sign(KEY_SECRET, body)).andExpect(status().isUnauthorized());   // the key secret is not the webhook secret
        webhook("evt_IT_3", body.replace("50000", "99999"), sign(WEBHOOK_SECRET, body)).andExpect(status().isUnauthorized());
        assertThat(jdbc.sql("select count(*) from provider_events where provider = 'razorpay' and event_id = 'evt_IT_3'").query(Integer.class).single()).isZero();
        PROVIDER.verify(0, getRequestedFor(urlPathMatching("/v1/orders/.*")));
        assertThat(fx.balance(wallet)).isZero();
    }

    @Test void webhookForAnOrderWeNeverMadeIsQuarantinedNotCredited() throws Exception {
        String body = capturedEvent("order_NOTOURS000001");
        webhook("evt_IT_4", body, sign(WEBHOOK_SECRET, body)).andExpect(status().isOk());
        assertThat(jdbc.sql("select processing_status from provider_events where provider = 'razorpay' and event_id = 'evt_IT_4'")
            .query(String.class).single()).isEqualTo("QUARANTINED");
    }

    @Test void anOrderNobodyPaysFailsOnlyAfterTheAbandonWindowAndNoMoneyMoves() throws Exception {
        var p = payWithRazorpay(50_000);
        stubOrder(p.orderId(), p.attempt(), 50_000, "failed");                // one declined try; the customer may still retry
        clock.advance(Duration.ofSeconds(6));
        statusCheck(p.intent()).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("PENDING"));
        clock.advance(Duration.ofMinutes(21));
        statusCheck(p.intent()).andExpect(status().isOk());
        assertThat(attemptColumn(p.attempt(), "provider_status")).isEqualTo("FAILED");
        assertThat(fx.balance(wallet)).isZero();
    }

    @Test void razorpayOutageLeavesThePaymentPendingNeverFailed() throws Exception {
        var p = payWithRazorpay(50_000);
        PROVIDER.stubFor(WireMock.get(urlPathMatching("/v1/orders/.*")).willReturn(aResponse().withStatus(503)));
        clock.advance(Duration.ofSeconds(6));
        statusCheck(p.intent()).andExpect(status().isOk()).andExpect(jsonPath("$.view").value(not("FAILED")));
        assertThat(attemptColumn(p.attempt(), "provider_status")).isNotEqualTo("FAILED");
    }

    @Test void topupPageAllowsRazorpayCheckoutAndSaysWhatTheCustomerIsUsing() throws Exception {
        var p = payWithRazorpay(50_000);
        mvc.perform(get("/topups/{id}", p.intent()).with(user(TestUsers.customer(customer)))).andExpect(status().isOk())
            .andExpect(header().string("Content-Security-Policy", allOf(containsString("script-src 'self' https://checkout.razorpay.com;"),
                containsString("frame-src https://api.razorpay.com"), not(containsString("unsafe-inline")))))
            .andExpect(content().string(allOf(containsString("Razorpay"), containsString("Test mode"), not(containsString("UPI · Simulation")))));
        mvc.perform(get("/wallet").with(user(TestUsers.customer(customer))))
            .andExpect(header().string("Content-Security-Policy", not(containsString("razorpay"))));
        mvc.perform(get("/login")).andExpect(content().string(allOf(containsString("Razorpay test mode"), not(containsString("payments are simulated")))));
    }
}
