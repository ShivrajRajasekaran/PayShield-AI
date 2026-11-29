package com.payshield.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.payshield.identity.CustomerRegistration;
import com.payshield.identity.Role;
import com.payshield.reconciliation.ReconciliationJob;
import com.payshield.support.FaultHooksTestConfiguration;
import com.payshield.support.Fixtures;
import com.payshield.support.MutableClock;
import com.payshield.support.TestClockConfiguration;
import com.payshield.support.TestUsers;
import com.payshield.support.TestcontainersConfiguration;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * §17 end to end against the REAL simulator: app on a real port, simulator as a child process, real signed webhooks over
 * HTTP, PostgreSQL in a container. The simulator's magic amounts (D4) select each fault. Its own Spring context (real port,
 * fault hook), so one extra container start, deliberately: this is the only place the two services meet in the build.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, TestClockConfiguration.class, FaultHooksTestConfiguration.class})
@Timeout(120)
class SimulatorE2EIT {
    static final int APP_PORT = port(), SIM_PORT = port();
    static RealSimulator sim;

    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc; @Autowired MutableClock clock; @Autowired ReconciliationJob reconciliation;
    @Autowired CustomerRegistration registration;
    Fixtures fx; UUID customer, wallet;

    static int port() { try { return RealSimulator.freePort(); } catch (java.io.IOException e) { throw new IllegalStateException(e); } }

    @DynamicPropertySource static void wire(DynamicPropertyRegistry r) {
        r.add("server.port", () -> APP_PORT);
        r.add("payshield.provider.simupi.base-url", () -> "http://localhost:" + SIM_PORT);
    }

    @BeforeAll static void startSimulator() throws Exception {
        sim = RealSimulator.start(SIM_PORT, "http://localhost:" + APP_PORT + "/api/v1/webhooks/simupi");
    }
    @AfterAll static void stopSimulator() { if (sim != null) sim.close(); }

    @BeforeEach void setUp() {
        clock.reset();
        fx = new Fixtures(jdbc);
        customer = fx.customer("CUSTOMER"); wallet = fx.wallet(customer, 0);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    String createIntent(long paise) throws Exception {
        return JsonPath.read(mvc.perform(post("/api/v1/topups").with(user(TestUsers.customer(customer))).with(csrf())
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amountPaise\":" + paise + ",\"currency\":\"INR\"}"))
            .andReturn().getResponse().getContentAsString(), "$.id");
    }
    ResultActions pay(String intent, String key, String cid) throws Exception {
        var req = post("/api/v1/topups/{id}/pay", intent).with(user(TestUsers.customer(customer))).with(csrf())
            .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content("{\"acknowledgeRisk\":false}");
        if (cid != null) req.header("X-Correlation-Id", cid);
        return mvc.perform(req);
    }
    /** Creates the intent, records a fresh LOW assessment (the D3 gate is PaymentGateIT's subject) and pays once. */
    String paid(long paise) throws Exception {
        String intent = createIntent(paise);
        fx.assessment(UUID.fromString(intent), "LOW", false, clock.instant());
        pay(intent, UUID.randomUUID().toString(), null);
        return intent;
    }
    String view(String intent) throws Exception {
        return JsonPath.read(mvc.perform(get("/api/v1/topups/{id}", intent).with(user(TestUsers.customer(customer))))
            .andReturn().getResponse().getContentAsString(), "$.view");
    }
    String attempt(String intent) {
        return jdbc.sql("select id::text from payment_attempts where intent_id = ?::uuid order by created_at limit 1").param(intent).query(String.class).single();
    }
    String facts(String attempt) {
        return jdbc.sql("select provider_status||'/'||wallet_status||'/'||recovery_status from payment_attempts where id = ?::uuid")
            .param(attempt).query(String.class).single();
    }
    int entries(String attempt, String type) {
        return jdbc.sql("select count(*) from wallet_entries where attempt_id = ?::uuid and entry_type = ?").params(attempt, type).query(Integer.class).single();
    }
    long balance() { return fx.balance(wallet); }
    List<String> events(String attempt) {
        return jdbc.sql("select event_type||':'||processing_status||' x'||delivery_count from provider_events where attempt_id = ?::uuid order by received_at, event_type")
            .param(attempt).query(String.class).list();
    }
    void awaitView(String intent, String expected) {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> assertThat(view(intent)).isEqualTo(expected));
    }
    void reconcileAfter(Duration d) { clock.advance(d); reconciliation.runOnce(); }

    // ---------------------------------------------------------------------------------------- §17 scenarios

    /** Normal payment: one confirmed payment, one credit; the webhook carries the pay request's correlation id back. */
    @Test void normalPaymentIsConfirmedBySignedWebhookAndCreditedOnce() throws Exception {
        String intent = createIntent(50_000);
        fx.assessment(UUID.fromString(intent), "LOW", false, clock.instant());
        pay(intent, UUID.randomUUID().toString(), "e2e-healthy-00000001");
        awaitView(intent, "COMPLETED");
        String a = attempt(intent);
        assertThat(facts(a)).isEqualTo("SUCCEEDED/CREDITED/NONE");
        assertThat(entries(a, "CREDIT")).isEqualTo(1);
        assertThat(balance()).isEqualTo(50_000);
        assertThat(events(a)).containsExactly("payment.succeeded:PROCESSED x1");
        assertThat(jdbc.sql("select correlation_id from audit_events where entity_id = ?::uuid and action = 'PROVIDER_STATUS_SUCCEEDED'")
            .param(a).query(String.class).single()).isEqualTo("e2e-healthy-00000001");             // app → simulator → webhook → app
    }

    /** Concurrent clicks on Pay: one attempt, one provider initiation, one credit. */
    @Test void concurrentPayClicksInitiateOncePerIntent() throws Exception {
        String intent = createIntent(50_000);
        fx.assessment(UUID.fromString(intent), "LOW", false, clock.instant());
        var start = new CountDownLatch(1);
        List<Future<Integer>> codes = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) codes.add(pool.submit(() -> {
                start.await();
                return pay(intent, UUID.randomUUID().toString(), null).andReturn().getResponse().getStatus();
            }));
            start.countDown();
        }
        for (var c : codes) assertThat(c.get()).isEqualTo(200);
        awaitView(intent, "COMPLETED");
        String a = attempt(intent);
        assertThat(jdbc.sql("select count(*) from payment_attempts where intent_id = ?::uuid").param(intent).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("select count(*) from audit_events where entity_id = ?::uuid and action like 'INITIATION_%'").param(a)
            .query(Integer.class).single()).as("one provider initiation").isEqualTo(1);
        assertThat(entries(a, "CREDIT")).isEqualTo(1);
    }

    /** ₹x.02: the simulator sends three copies of the success concurrently. One credit; the duplicates are harmless. */
    @Test void concurrentDuplicateCallbacksCreditOnce() throws Exception {
        String a = attempt(paid(50_002));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(events(a)).containsExactly("payment.succeeded:PROCESSED x3"));
        assertThat(entries(a, "CREDIT")).isEqualTo(1);
        assertThat(balance()).isEqualTo(50_002);
    }

    /** ₹x.03: a stale "pending" is delivered AFTER the success. Valid transitions prevent the regression. */
    @Test void anOutOfOrderCallbackCannotRegressASuccess() throws Exception {
        String intent = paid(50_003), a = attempt(intent);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
            assertThat(events(a)).containsExactlyInAnyOrder("payment.succeeded:PROCESSED x1", "payment.pending:IGNORED x1"));
        assertThat(facts(a)).isEqualTo("SUCCEEDED/CREDITED/NONE");
        assertThat(view(intent)).isEqualTo("COMPLETED");
    }

    /** ₹x.01: the provider settles but never calls back. Reconciliation polls after the confirmation deadline and credits. */
    @Test void aLostCallbackIsDiscoveredByPollingAndCredited() throws Exception {
        String intent = paid(50_001), a = attempt(intent);
        await().atMost(Duration.ofSeconds(10)).until(() -> sim.lookup(a).contains("\"SUCCEEDED\""));   // provider-side truth
        assertThat(view(intent)).isEqualTo("PENDING");
        assertThat(events(a)).isEmpty();
        reconcileAfter(Duration.ofSeconds(61));                                       // past the 60 s confirmation deadline
        assertThat(view(intent)).isEqualTo("COMPLETED");
        assertThat(entries(a, "CREDIT")).isEqualTo(1);
        assertThat(jdbc.sql("select status||':'||reason from reconciliation_cases where attempt_id = ?::uuid").param(a).query(String.class).single())
            .isEqualTo("RESOLVED:CONFIRMATION_OVERDUE");
    }

    /**
     * ₹x.05 + a real client disconnect: the provider ACCEPTS but answers after the app's 3 s read timeout, and the
     * customer's own HTTP request gives up after 1 s. The intent stays queryable, the success webhook settles it, a retried
     * click (same key) is a replay and a fresh click (new key) joins it: exactly one initiation, one credit.
     */
    @Test void timeoutAfterProviderAcceptanceWithAClientDisconnectNeverPaysTwice() throws Exception {
        var browser = Browser.signIn(registration, APP_PORT);
        String intent = browser.createIntent(50_005);
        fx.assessment(UUID.fromString(intent), "LOW", false, clock.instant());
        String key = UUID.randomUUID().toString();

        assertThatThrownBy(() -> browser.pay(intent, key, Duration.ofSeconds(1))).isInstanceOf(HttpTimeoutException.class);   // the client is gone

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->                       // ...the server carried on regardless
            assertThat(jdbc.sql("select count(*) from audit_events a join payment_attempts p on p.id = a.entity_id where p.intent_id = ?::uuid and a.action = 'INITIATION_INDETERMINATE'")
                .param(intent).query(Integer.class).single()).isEqualTo(1));
        String a = attempt(intent);
        // the customer reconnects: the intent is queryable through their own session, and the webhook (not a retry) settled it
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
            assertThat((String) JsonPath.read(browser.get("/api/v1/topups/" + intent).body(), "$.view")).isEqualTo("COMPLETED"));

        var replay = browser.pay(intent, key, Duration.ofSeconds(10));
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(browser.pay(intent, UUID.randomUUID().toString(), Duration.ofSeconds(10)).statusCode()).isEqualTo(200);   // joins, no new charge

        assertThat(jdbc.sql("select count(*) from payment_attempts where intent_id = ?::uuid").param(intent).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("select count(*) from audit_events where entity_id = ?::uuid and action like 'INITIATION_%'").param(a)
            .query(Integer.class).single()).as("no blind re-initiation").isEqualTo(1);
        assertThat(facts(a)).isEqualTo("SUCCEEDED/CREDITED/NONE");                     // the late timeout did not regress it
        assertThat(entries(a, "CREDIT")).isEqualTo(1);
    }

    /** ₹x.07: a verified final failure. No credit; paying again is allowed (a cleanly failed attempt frees the intent). */
    @Test void aFinalFailureCreditsNothingAndAllowsARetry() throws Exception {
        String intent = paid(50_007), a = attempt(intent);
        awaitView(intent, "FAILED");
        assertThat(facts(a)).isEqualTo("FAILED/NOT_CREDITED/NONE");
        assertThat(balance()).isZero();
        assertThat((Boolean) JsonPath.read(mvc.perform(get("/api/v1/topups/{id}", intent).with(user(TestUsers.customer(customer))))
            .andReturn().getResponse().getContentAsString(), "$.canPay")).isTrue();
    }

    /** ₹x.08: success, then a verified reversal. One compensating entry; the customer sees Reversed, never a stale Completed. */
    @Test void aVerifiedReversalCompensatesTheCreditOnce() throws Exception {
        String intent = paid(50_008), a = attempt(intent);
        awaitView(intent, "COMPLETED");
        awaitView(intent, "REVERSED");
        assertThat(facts(a)).isEqualTo("SUCCEEDED/REVERSED/REVERSED");
        assertThat(entries(a, "CREDIT")).isEqualTo(1);
        assertThat(entries(a, "REVERSAL")).isEqualTo(1);
        assertThat(balance()).isZero();
    }

    /** ₹x.09: success, then a verified refund. Refunded only on the provider's confirmation; no unbacked credit remains. */
    @Test void aVerifiedRefundLeavesNoUnbackedCredit() throws Exception {
        String intent = paid(50_009), a = attempt(intent);
        awaitView(intent, "REFUNDED");
        assertThat(facts(a)).isEqualTo("SUCCEEDED/REVERSED/REFUNDED");
        assertThat(balance()).isZero();
    }

    /** ₹x.10: the provider records and reports a different amount. Quarantined, escalated, never credited. */
    @Test void aMismatchedAmountIsQuarantinedAndNeverCredited() throws Exception {
        String intent = paid(50_010), a = attempt(intent);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(events(a)).containsExactly("payment.succeeded:QUARANTINED x1"));
        assertThat(facts(a)).endsWith("/NOT_CREDITED/ESCALATED");
        assertThat(view(intent)).isEqualTo("UNDER_REVIEW");
        assertThat(balance()).isZero();
    }

    /** ₹x.11: the webhook is signed with the wrong key. Rejected (never stored as an event); polling still settles it. */
    @Test void anInvalidSignatureIsRejectedAndPollingStillSettles() throws Exception {
        int before = jdbc.sql("select count(*) from webhook_rejections where reason = 'SIGNATURE_MISMATCH'").query(Integer.class).single();
        String intent = paid(50_011), a = attempt(intent);
        await().atMost(Duration.ofSeconds(20)).until(() ->
            jdbc.sql("select count(*) from webhook_rejections where reason = 'SIGNATURE_MISMATCH'").query(Integer.class).single() > before);
        assertThat(events(a)).isEmpty();
        assertThat(view(intent)).isEqualTo("PENDING");
        reconcileAfter(Duration.ofSeconds(61));
        assertThat(view(intent)).isEqualTo("COMPLETED");
        assertThat(entries(a, "CREDIT")).isEqualTo(1);
    }

    /** ₹x.12 (app-side fault): the wallet write fails after a verified success. Credit stays pending; reconciliation retries once. */
    @Test void aWalletDbFailureAfterVerifiedSuccessIsRetriedSafely() throws Exception {
        String intent = paid(FaultHooksTestConfiguration.WALLET_DB_FAIL_PAISE), a = attempt(intent);
        // State and credit are separate transactions: SUCCEEDED/NOT_CREDITED (between them) already reads PAID_CREDIT_PENDING,
        // so wait for the recorded credit failure itself, not the view.
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200))
            .untilAsserted(() -> assertThat(facts(a)).isEqualTo("SUCCEEDED/CREDIT_EXCEPTION/RECONCILIATION_PENDING"));
        assertThat(view(intent)).isEqualTo("PAID_CREDIT_PENDING");
        assertThat(balance()).isZero();
        reconcileAfter(Duration.ofSeconds(6));
        assertThat(view(intent)).isEqualTo("COMPLETED");
        assertThat(entries(a, "CREDIT")).isEqualTo(1);
        assertThat(balance()).isEqualTo(FaultHooksTestConfiguration.WALLET_DB_FAIL_PAISE);
    }

    // ------------------------------------------------------------------------------------ a real browser session

    /** A signed-in customer over real HTTP (cookies + CSRF), so a request can genuinely time out on the client side. */
    record Browser(HttpClient http, String base, String csrfHeader, String csrfToken) {
        private static final Pattern FORM_CSRF = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");
        private static final Pattern META = Pattern.compile("name=\"_csrf(_header)?\" content=\"([^\"]+)\"");

        static Browser signIn(CustomerRegistration registration, int port) throws Exception {
            String email = "e2e-" + UUID.randomUUID().toString().substring(0, 8) + "@payshield.test", password = "E2e-Pw-" + UUID.randomUUID();
            registration.register(email, password, Role.CUSTOMER);
            var http = HttpClient.newBuilder().cookieHandler(new CookieManager()).followRedirects(HttpClient.Redirect.NEVER).build();
            String base = "http://localhost:" + port;
            var login = http.send(HttpRequest.newBuilder(URI.create(base + "/login")).build(), HttpResponse.BodyHandlers.ofString());
            var m = FORM_CSRF.matcher(login.body()); assertThat(m.find()).isTrue();
            String form = "username=" + enc(email) + "&password=" + enc(password) + "&_csrf=" + enc(m.group(1));
            var signedIn = http.send(HttpRequest.newBuilder(URI.create(base + "/login")).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(signedIn.headers().firstValue("Location").orElse("")).doesNotContain("error");
            var page = http.send(HttpRequest.newBuilder(URI.create(base + "/wallet")).build(), HttpResponse.BodyHandlers.ofString());
            String header = null, token = null;
            for (var meta = META.matcher(page.body()); meta.find(); ) { if (meta.group(1) == null) token = meta.group(2); else header = meta.group(2); }
            return new Browser(http, base, header, token);
        }

        String createIntent(long paise) throws Exception {
            var res = send("/api/v1/topups", "{\"amountPaise\":" + paise + ",\"currency\":\"INR\"}", UUID.randomUUID().toString(), Duration.ofSeconds(10));
            assertThat(res.statusCode()).isEqualTo(201);
            return JsonPath.read(res.body(), "$.id");
        }
        HttpResponse<String> pay(String intent, String key, Duration timeout) throws Exception {
            return send("/api/v1/topups/" + intent + "/pay", "{\"acknowledgeRisk\":false}", key, timeout);
        }
        HttpResponse<String> get(String path) throws Exception {
            return http.send(HttpRequest.newBuilder(URI.create(base + path)).header("Accept", "application/json").build(), HttpResponse.BodyHandlers.ofString());
        }
        private HttpResponse<String> send(String path, String json, String key, Duration timeout) throws Exception {
            return http.send(HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout).header("Content-Type", "application/json")
                .header("Accept", "application/json").header(csrfHeader, csrfToken).header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
        }
        private static String enc(String s) { return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8); }
    }
}
