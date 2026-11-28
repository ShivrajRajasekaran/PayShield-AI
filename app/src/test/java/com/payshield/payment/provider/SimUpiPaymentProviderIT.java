package com.payshield.payment.provider;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.http.Fault;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.support.IntegrationTestBase;
import java.net.ServerSocket;
import java.net.URI;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

@ExtendWith(OutputCaptureExtension.class)
class SimUpiPaymentProviderIT extends IntegrationTestBase {
    static final String KEY = "test-sim-api-key-000000000000000000";
    static final ProviderPaymentRequest REQ = new ProviderPaymentRequest("11111111-2222-3333-4444-555555555555", 50_000, "INR");
    static final String PATH = "/sim/v1/payments/" + REQ.merchantReference();

    @Autowired SimUpiPaymentProvider provider; @Autowired RestClient.Builder builder; @Autowired TransactionTemplate tx;

    static String payment(String amountJson, String status, String recovery) {
        return "{\"providerReference\":\"SIM-ABC\",\"merchantReference\":\"" + REQ.merchantReference() + "\",\"amountPaise\":" + amountJson
            + ",\"currency\":\"INR\",\"status\":\"" + status + "\",\"recovery\":\"" + recovery + "\"}";
    }

    static void stubInitiate(int status, String body) {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)));
    }

    static void assertNoSecretsLogged(CapturedOutput out) {
        assertThat(out.getAll()).doesNotContain(KEY).doesNotContain("Bearer").doesNotContain("SIM-ABC").doesNotContain(REQ.merchantReference());
    }

    // ---- initiate ----

    @Test void acceptedOn201WithBearerAndIdempotencyKey(CapturedOutput out) {
        stubInitiate(201, payment("50000", "PENDING", "NONE"));
        var r = provider.initiate(REQ, "ps-key-1");
        assertThat(r).isEqualTo(new InitiationResult.Accepted("SIM-ABC", ProviderStatus.PENDING));
        PROVIDER.verify(postRequestedFor(urlEqualTo("/sim/v1/payments"))
            .withHeader("Authorization", equalTo("Bearer " + KEY))
            .withHeader("Idempotency-Key", equalTo("ps-key-1"))
            .withHeader("Content-Type", containing("application/json"))
            .withRequestBody(equalToJson("{\"merchantReference\":\"" + REQ.merchantReference() + "\",\"amountPaise\":50000,\"currency\":\"INR\"}"))
            .withRequestBody(matching(".*\"amountPaise\":50000[,}].*")));
        assertNoSecretsLogged(out);
    }

    @Test void acceptedOn200IdempotentReplay() {
        stubInitiate(200, payment("50000", "SUCCEEDED", "NONE"));
        assertThat(provider.initiate(REQ, "ps-key-1")).isEqualTo(new InitiationResult.Accepted("SIM-ABC", ProviderStatus.SUCCEEDED));
    }

    @Test void unknownProviderStatusIsAcceptedAsUnknownNeverSuccess() {
        stubInitiate(201, payment("50000", "SETTLING", "NONE"));
        assertThat(provider.initiate(REQ, "k")).isEqualTo(new InitiationResult.Accepted("SIM-ABC", ProviderStatus.UNKNOWN));
    }

    @ParameterizedTest @ValueSource(ints = {400, 422})
    void rejectedOnValidationFailure(int status) {
        stubInitiate(status, "{\"error\":\"VALIDATION\"}");
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Rejected.class);
    }

    @ParameterizedTest @ValueSource(strings = {"IDEMPOTENCY_KEY_REUSED", "MERCHANT_REFERENCE_IN_USE"})
    void conflictIsIndeterminate(String error) {
        stubInitiate(409, "{\"error\":\"" + error + "\"}");
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
    }

    @ParameterizedTest @ValueSource(ints = {500, 502, 503, 504, 202, 404, 429})
    void serverErrorsAndUnexpectedStatusesAreIndeterminate(int status) {
        stubInitiate(status, "");
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
    }

    @Test void unauthorizedIsIndeterminateAndLoggedAsMisconfiguration(CapturedOutput out) {
        stubInitiate(401, "{\"error\":\"UNAUTHORIZED\"}");
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
        assertThat(out.getAll()).containsPattern("ERROR .*op=initiate outcome=Indeterminate http=401.*SIM_API_KEY");
        assertNoSecretsLogged(out);
    }

    @Test void timeoutIsIndeterminateAndBounded(CapturedOutput out) {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withFixedDelay(5_000)));
        var start = Instant.now();
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofMillis(4_000));
        assertNoSecretsLogged(out);
    }

    @Test void slowBodyIsBoundedByReadTimeout() {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
            .withBody(payment("50000", "SUCCEEDED", "NONE")).withChunkedDribbleDelay(20, 6_000)));
        var start = Instant.now();
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofMillis(4_500));
    }

    @ParameterizedTest @EnumSource(value = Fault.class, names = {"CONNECTION_RESET_BY_PEER", "EMPTY_RESPONSE", "RANDOM_DATA_THEN_CLOSE", "MALFORMED_RESPONSE_CHUNK"})
    void connectionFaultsAreIndeterminate(Fault fault) {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withFault(fault)));
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
    }

    @Test void connectionRefusedIsIndeterminateAndLookupUnavailable() throws Exception {
        int closedPort;
        try (var s = new ServerSocket(0)) { closedPort = s.getLocalPort(); }
        var down = new SimUpiPaymentProvider(builder, new SimUpiProperties(URI.create("http://127.0.0.1:" + closedPort), KEY, null, null));
        assertThat(down.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
        assertThat(down.lookup(REQ.merchantReference())).isInstanceOf(LookupResult.Unavailable.class);
        assertThat(down.probeHealth().ok()).isFalse();
    }

    /** A 2xx we cannot read, or that does not echo our request, is not evidence of acceptance (nor of refusal). */
    @ParameterizedTest
    @ValueSource(strings = {
        "{\"providerReference\":\"SIM-ABC\",\"merchantReference\":\"11111111-2222-3333-4444-555555555555\",\"amountPaise\":\"50000\",\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}",
        "{\"providerReference\":\"SIM-ABC\",\"merchantReference\":\"11111111-2222-3333-4444-555555555555\",\"amountPaise\":500.5,\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}",
        "{\"providerReference\":\"SIM-ABC\",\"merchantReference\":\"11111111-2222-3333-4444-555555555555\",\"amountPaise\":49999,\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}",
        "{\"providerReference\":\"SIM-ABC\",\"merchantReference\":\"99999999-2222-3333-4444-555555555555\",\"amountPaise\":50000,\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}",
        "{\"merchantReference\":\"11111111-2222-3333-4444-555555555555\",\"amountPaise\":50000,\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}",
        "{\"providerReference\":\"SIM-ABC\",\"merchantReference\":\"11111111-2222-3333-4444-555555555555\",\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}",
        "{\"providerReference\":\"SIM-ABC\",\"merchantReference\":\"11111111-2222-3333-4444-555555555555\",\"amountPaise\":50000,\"currency\":\"INR\",\"recovery\":\"NONE\"}",
        "{\"providerReference\":\"SIM-ABC\"",
        "<html>gateway</html>",
        "",
        "null"})
    void malformedSuccessBodyIsIndeterminate(String body) {
        stubInitiate(201, body);
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
    }

    @Test void refusesToRunInsideATransaction() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> provider.initiate(REQ, "k"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> provider.lookup(REQ.merchantReference()))).isInstanceOf(IllegalStateException.class);
        assertThat(PROVIDER.getAllServeEvents()).isEmpty();
    }

    // ---- lookup ----

    @Test void lookupMapsFoundNotFoundAndUnavailable() {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SUCCEEDED", "NONE"))));
        var found = (LookupResult.Found) provider.lookup(REQ.merchantReference());
        assertThat(found.snapshot()).isEqualTo(new ProviderPaymentSnapshot("SIM-ABC", REQ.merchantReference(), 50_000, "INR",
            ProviderStatus.SUCCEEDED, RecoveryEvidence.NONE));
        PROVIDER.verify(getRequestedFor(urlEqualTo(PATH)).withHeader("Authorization", equalTo("Bearer " + KEY)));

        PROVIDER.stubFor(get("/sim/v1/payments/missing").willReturn(notFound()));
        assertThat(provider.lookup("missing")).isInstanceOf(LookupResult.NotFound.class);
        PROVIDER.stubFor(get("/sim/v1/payments/down").willReturn(serverError()));
        assertThat(provider.lookup("down")).isInstanceOf(LookupResult.Unavailable.class);
    }

    @ParameterizedTest @EnumSource(RecoveryEvidence.class)
    void lookupMapsEveryKnownRecovery(RecoveryEvidence recovery) {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SUCCEEDED", recovery.name()))));
        assertThat(provider.lookup(REQ.merchantReference())).isInstanceOfSatisfying(LookupResult.Found.class,
            f -> assertThat(f.snapshot().recovery()).isEqualTo(recovery));
    }

    @Test void lookupUnknownStatusIsUnknown() {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SETTLING", "NONE"))));
        assertThat(provider.lookup(REQ.merchantReference())).isInstanceOfSatisfying(LookupResult.Found.class,
            f -> assertThat(f.snapshot().status()).isEqualTo(ProviderStatus.UNKNOWN));
    }

    @Test void lookupUnknownRecoveryIsUnavailableNotNone(CapturedOutput out) {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SUCCEEDED", "CHARGEBACK"))));
        assertThat(provider.lookup(REQ.merchantReference())).isInstanceOf(LookupResult.Unavailable.class);
        assertThat(out.getAll()).containsPattern("WARN .*unknownRecovery=CHARGEBACK");
    }

    @ParameterizedTest @ValueSource(ints = {401, 403, 500, 503, 400, 429})
    void lookupNon200Non404IsUnavailable(int status) {
        PROVIDER.stubFor(get(PATH).willReturn(aResponse().withStatus(status)));
        assertThat(provider.lookup(REQ.merchantReference())).isInstanceOf(LookupResult.Unavailable.class);
    }

    @Test void lookupUnauthorizedLogsMisconfiguration(CapturedOutput out) {
        PROVIDER.stubFor(get(PATH).willReturn(aResponse().withStatus(401)));
        assertThat(provider.lookup(REQ.merchantReference())).isInstanceOf(LookupResult.Unavailable.class);
        assertThat(out.getAll()).containsPattern("ERROR .*op=lookup outcome=Unavailable http=401");
        assertNoSecretsLogged(out);
    }

    @Test void lookupTimeoutIsUnavailableAndBounded() {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SUCCEEDED", "NONE")).withFixedDelay(5_000)));
        var start = Instant.now();
        assertThat(provider.lookup(REQ.merchantReference())).isInstanceOf(LookupResult.Unavailable.class);
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofMillis(4_000));
    }

    @ParameterizedTest @EnumSource(value = Fault.class, names = {"CONNECTION_RESET_BY_PEER", "EMPTY_RESPONSE"})
    void lookupConnectionFaultIsUnavailable(Fault fault) {
        PROVIDER.stubFor(get(PATH).willReturn(aResponse().withFault(fault)));
        assertThat(provider.lookup(REQ.merchantReference())).isInstanceOf(LookupResult.Unavailable.class);
    }

    @ParameterizedTest @ValueSource(strings = {"\"50000\"", "500.5", "null"})
    void lookupMalformedAmountIsUnavailable(String amountJson) {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment(amountJson, "SUCCEEDED", "NONE"))));
        assertThat(provider.lookup(REQ.merchantReference())).isInstanceOf(LookupResult.Unavailable.class);
    }

    @Test void lookupOfAnotherPaymentIsUnavailable() {
        PROVIDER.stubFor(get("/sim/v1/payments/22222222-2222-3333-4444-555555555555").willReturn(okJson(payment("50000", "SUCCEEDED", "NONE"))));
        assertThat(provider.lookup("22222222-2222-3333-4444-555555555555")).isInstanceOf(LookupResult.Unavailable.class);
    }

    @Test void lookupNotJsonIsUnavailable() {
        PROVIDER.stubFor(get(PATH).willReturn(ok("<html>proxy</html>").withHeader("Content-Type", "text/html")));
        assertThat(provider.lookup(REQ.merchantReference())).isInstanceOf(LookupResult.Unavailable.class);
    }

    @Test void lookupEncodesTheMerchantReferenceAsOnePathSegment() {
        PROVIDER.stubFor(any(anyUrl()).willReturn(notFound()));
        assertThat(provider.lookup("abc?x=1#y")).isInstanceOf(LookupResult.NotFound.class);
        PROVIDER.verify(getRequestedFor(urlEqualTo("/sim/v1/payments/abc%3Fx%3D1%23y")));
    }

    // ---- probes ----

    @Test void probesReportUpWithLatencyAndBearer() {
        PROVIDER.stubFor(get("/sim/v1/health").willReturn(okJson("{\"status\":\"UP\"}")));
        PROVIDER.stubFor(get("/sim/v1/merchant/ping").willReturn(okJson("{\"status\":\"UP\"}")));
        assertThat(provider.probeHealth()).satisfies(p -> { assertThat(p.ok()).isTrue(); assertThat(p.latencyMs()).isBetween(0L, 2_000L); });
        assertThat(provider.probeMerchant().ok()).isTrue();
        PROVIDER.verify(getRequestedFor(urlEqualTo("/sim/v1/health")).withHeader("Authorization", equalTo("Bearer " + KEY)));
        PROVIDER.verify(getRequestedFor(urlEqualTo("/sim/v1/merchant/ping")).withHeader("Authorization", equalTo("Bearer " + KEY)));
    }

    @Test void probeFailuresAreNotOkAndNeverThrow() {
        PROVIDER.stubFor(get("/sim/v1/health").willReturn(serviceUnavailable()));
        assertThat(provider.probeHealth().ok()).isFalse();
        PROVIDER.stubFor(get("/sim/v1/health").willReturn(okJson("{\"status\":\"DOWN\"}")));
        assertThat(provider.probeHealth().ok()).isFalse();
        PROVIDER.stubFor(get("/sim/v1/health").willReturn(ok("not json")));
        assertThat(provider.probeHealth().ok()).isFalse();
        PROVIDER.stubFor(get("/sim/v1/merchant/ping").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertThat(provider.probeMerchant().ok()).isFalse();
    }

    @Test void probeTimeoutIsNotOkWithMeasuredLatency() {
        PROVIDER.stubFor(get("/sim/v1/merchant/ping").willReturn(okJson("{\"status\":\"UP\"}").withFixedDelay(5_000)));
        var p = provider.probeMerchant();
        assertThat(p.ok()).isFalse();
        assertThat(p.latencyMs()).isBetween(2_500L, 4_000L);
    }
}
