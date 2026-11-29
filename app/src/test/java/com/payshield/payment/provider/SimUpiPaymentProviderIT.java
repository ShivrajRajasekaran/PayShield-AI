package com.payshield.payment.provider;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.github.tomakehurst.wiremock.http.Fault;
import com.payshield.payment.provider.InitiationResult.Indeterminate;
import com.payshield.payment.provider.LookupResult.Unavailable;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.support.IntegrationTestBase;
import java.net.ServerSocket;
import java.net.URI;
import java.time.*;
import java.util.LinkedHashMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

@ExtendWith(OutputCaptureExtension.class)
class SimUpiPaymentProviderIT extends IntegrationTestBase {
    static final String KEY = "test-sim-api-key-000000000000000000";
    static final String MR = "11111111-2222-3333-4444-555555555555";
    static final String IDEM = "ps-key-0001";
    static final ProviderPaymentRequest REQ = new ProviderPaymentRequest(MR, 50_000, "INR");
    static final String PATH = "/sim/v1/payments/" + MR;
    static final Duration FAST = Duration.ofMillis(300);

    @Autowired SimUpiPaymentProvider provider; @Autowired RestClient.Builder builder; @Autowired TransactionTemplate tx;

    /** A separate adapter on the same WireMock (own auth-log rate limiter, optionally a short read timeout). */
    SimUpiPaymentProvider fresh(Duration readTimeout) {
        return new SimUpiPaymentProvider(builder.clone(), new SimUpiProperties(URI.create(PROVIDER.baseUrl()), KEY, null, readTimeout), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    /** Raw JSON values; null means the field is absent. */
    static String json(String providerReference, String merchantReference, String amountPaise, String currency, String status, String recovery) {
        var f = new LinkedHashMap<String, String>();
        f.put("providerReference", providerReference); f.put("merchantReference", merchantReference); f.put("amountPaise", amountPaise);
        f.put("currency", currency); f.put("status", status); f.put("recovery", recovery);
        return f.entrySet().stream().filter(e -> e.getValue() != null).map(e -> "\"" + e.getKey() + "\":" + e.getValue()).collect(joining(",", "{", "}"));
    }

    static String q(String s) { return "\"" + s + "\""; }

    static String payment(String amountJson, String status, String recovery) {
        return json(q("SIM-ABC"), q(MR), amountJson, q("INR"), q(status), q(recovery));
    }

    static void stubInitiate(int status, String body) {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)));
    }

    static void assertNoSecretsLogged(CapturedOutput out) {
        assertThat(out.getAll()).doesNotContain(KEY).doesNotContain("Bearer").doesNotContain("SIM-ABC").doesNotContain(MR).doesNotContain(IDEM);
    }

    static long lines(CapturedOutput out, String regex) {
        return out.getAll().lines().filter(l -> l.matches(".*" + regex + ".*")).count();
    }

    // ---- initiate ----

    @Test void acceptedOn201WithBearerAndIdempotencyKey(CapturedOutput out) {
        stubInitiate(201, payment("50000", "PENDING", "NONE"));
        var r = provider.initiate(REQ, IDEM);
        assertThat(r).isEqualTo(new InitiationResult.Accepted("SIM-ABC", ProviderStatus.PENDING));
        PROVIDER.verify(postRequestedFor(urlEqualTo("/sim/v1/payments"))
            .withHeader("Authorization", equalTo("Bearer " + KEY))
            .withHeader("Idempotency-Key", equalTo(IDEM))
            .withHeader("Content-Type", containing("application/json"))
            .withRequestBody(equalToJson("{\"merchantReference\":\"" + MR + "\",\"amountPaise\":50000,\"currency\":\"INR\"}"))
            .withRequestBody(matching(".*\"amountPaise\":50000[,}].*")));
        assertNoSecretsLogged(out);
    }

    @Test void acceptedOn200IdempotentReplay() {
        stubInitiate(200, payment("50000", "SUCCEEDED", "NONE"));
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new InitiationResult.Accepted("SIM-ABC", ProviderStatus.SUCCEEDED));
    }

    /** Recovery evidence on an initiation answer (e.g. a replay of a reversed payment) must go through lookup, never be credited. */
    @ParameterizedTest @ValueSource(strings = {"REVERSED", "REFUND_PENDING", "REFUNDED", "CHARGEBACK"})
    void initiationReportingRecoveryIsIndeterminate(String recovery, CapturedOutput out) {
        stubInitiate(200, payment("50000", "SUCCEEDED", recovery));
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new InitiationResult.Indeterminate("RECOVERY_ON_INITIATION"));
        assertThat(out.getAll()).containsPattern("WARN .*op=initiate outcome=Indeterminate reason=RECOVERY_ON_INITIATION http=200 recovery=" + recovery);
    }

    @Test void unknownProviderStatusIsAcceptedAsUnknownNeverSuccess() {
        stubInitiate(201, payment("50000", "SETTLING", "NONE"));
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new InitiationResult.Accepted("SIM-ABC", ProviderStatus.UNKNOWN));
    }

    @ParameterizedTest @ValueSource(ints = {400, 422})
    void rejectedOnValidationFailure(int status) {
        stubInitiate(status, "{\"error\":\"VALIDATION\"}");
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new InitiationResult.Rejected("HTTP_4XX"));
    }

    @ParameterizedTest @ValueSource(strings = {"IDEMPOTENCY_KEY_REUSED", "MERCHANT_REFERENCE_IN_USE"})
    void conflictIsIndeterminate(String error) {
        stubInitiate(409, "{\"error\":\"" + error + "\"}");
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new Indeterminate("HTTP_409"));
    }

    @ParameterizedTest
    @CsvSource({"500,HTTP_5XX", "502,HTTP_5XX", "503,HTTP_5XX", "504,HTTP_5XX", "404,HTTP_4XX", "429,HTTP_4XX", "202,UNEXPECTED_STATUS", "302,UNEXPECTED_STATUS"})
    void otherStatusesAreIndeterminateWithReason(int status, String reason, CapturedOutput out) {
        stubInitiate(status, "");
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new Indeterminate(reason));
        assertThat(out.getAll()).containsPattern("WARN .*op=initiate outcome=Indeterminate reason=" + reason + " http=" + status);
    }

    @ParameterizedTest @ValueSource(ints = {301, 302, 307, 308})
    void redirectsAreNotFollowedSoTheBearerIsNeverForwarded(int status) {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(status).withHeader("Location", PROVIDER.baseUrl() + "/elsewhere")));
        PROVIDER.stubFor(get(PATH).willReturn(aResponse().withStatus(status).withHeader("Location", PROVIDER.baseUrl() + "/elsewhere")));
        PROVIDER.stubFor(any(urlEqualTo("/elsewhere")).willReturn(okJson(payment("50000", "SUCCEEDED", "NONE"))));
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new Indeterminate("UNEXPECTED_STATUS"));
        assertThat(provider.lookup(MR)).isEqualTo(new Unavailable("UNEXPECTED_STATUS"));
        PROVIDER.verify(0, anyRequestedFor(urlEqualTo("/elsewhere")));
    }

    @Test void authRejectionIsIndeterminateAndErrorLoggedAtMostOncePerMinute(CapturedOutput out) {
        var adapter = fresh(null);
        stubInitiate(401, "{\"error\":\"UNAUTHORIZED\"}");
        PROVIDER.stubFor(get(PATH).willReturn(aResponse().withStatus(403)));
        assertThat(adapter.initiate(REQ, IDEM)).isEqualTo(new Indeterminate("AUTH_REJECTED"));
        assertThat(adapter.initiate(REQ, IDEM)).isEqualTo(new Indeterminate("AUTH_REJECTED"));
        assertThat(adapter.lookup(MR)).isEqualTo(new Unavailable("AUTH_REJECTED"));
        assertThat(lines(out, "ERROR .*reason=AUTH_REJECTED http=401 .*SIM_API_KEY")).isEqualTo(1);
        assertThat(lines(out, "WARN .*reason=AUTH_REJECTED http=40[13] .*SIM_API_KEY")).isEqualTo(2);
        assertNoSecretsLogged(out);
    }

    /** The one real-time timeout case: default 3 s read timeout vs a 5 s provider stall. */
    @Test void timeoutIsIndeterminateAndBounded(CapturedOutput out) {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withFixedDelay(5_000)));
        var start = Instant.now();
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new Indeterminate("TIMEOUT"));
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofMillis(4_000));
        assertThat(out.getAll()).containsPattern("WARN .*op=initiate outcome=Indeterminate reason=TIMEOUT http=- cause=ResourceAccessException>.*HttpTimeoutException");
        assertNoSecretsLogged(out);
    }

    @Test void slowBodyIsBoundedByTheTotalReadDeadline() {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
            .withBody(payment("50000", "SUCCEEDED", "NONE")).withChunkedDribbleDelay(20, 2_000)));
        var start = Instant.now();
        assertThat(fresh(FAST).initiate(REQ, IDEM)).isInstanceOf(Indeterminate.class);
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofMillis(1_200));
    }

    @ParameterizedTest @EnumSource(value = Fault.class, names = {"CONNECTION_RESET_BY_PEER", "EMPTY_RESPONSE", "RANDOM_DATA_THEN_CLOSE", "MALFORMED_RESPONSE_CHUNK"})
    void connectionFaultsAreIndeterminate(Fault fault) {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withFault(fault)));
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new Indeterminate("IO"));
    }

    @Test void connectionRefusedIsIndeterminateAndLookupUnavailable(CapturedOutput out) throws Exception {
        int closedPort;
        try (var s = new ServerSocket(0)) { closedPort = s.getLocalPort(); }
        var down = new SimUpiPaymentProvider(builder, new SimUpiProperties(URI.create("http://127.0.0.1:" + closedPort), KEY, null, null), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        assertThat(down.initiate(REQ, IDEM)).isEqualTo(new Indeterminate("IO"));
        assertThat(down.lookup(MR)).isEqualTo(new Unavailable("IO"));
        assertThat(down.probeHealth().ok()).isFalse();
        assertThat(out.getAll()).containsPattern("reason=IO http=- cause=ResourceAccessException>.*ConnectException");
    }

    static Stream<Arguments> malformedInitiationBodies() {
        return Stream.of(
            arguments(json(q("SIM-ABC"), q(MR), q("50000"), q("INR"), q("PENDING"), q("NONE")), "UNREADABLE_BODY"),
            arguments(json(q("SIM-ABC"), q(MR), "500.5", q("INR"), q("PENDING"), q("NONE")), "UNREADABLE_BODY"),
            arguments("{\"providerReference\":\"SIM-ABC\"", "UNREADABLE_BODY"),
            arguments("<html>gateway</html>", "UNREADABLE_BODY"),
            arguments("", "UNREADABLE_BODY"),
            arguments("null", "UNREADABLE_BODY"),
            arguments(json(null, q(MR), "50000", q("INR"), q("PENDING"), q("NONE")), "MISSING_FIELD"),
            arguments(json(q(""), q(MR), "50000", q("INR"), q("PENDING"), q("NONE")), "MISSING_FIELD"),
            arguments(json(q("SIM-ABC"), q(MR), null, q("INR"), q("PENDING"), q("NONE")), "MISSING_FIELD"),
            arguments(json(q("SIM-ABC"), q(MR), "50000", q("INR"), null, q("NONE")), "MISSING_FIELD"),
            arguments(json(q("SIM-ABC"), q(MR), "49999", q("INR"), q("PENDING"), q("NONE")), "ECHO_MISMATCH"),
            arguments(json(q("SIM-ABC"), q("99999999-2222-3333-4444-555555555555"), "50000", q("INR"), q("PENDING"), q("NONE")), "ECHO_MISMATCH"),
            arguments(json(q("SIM-ABC"), q(MR), "50000", q("USD"), q("PENDING"), q("NONE")), "ECHO_MISMATCH"));
    }

    /** A 2xx we cannot read, or that does not echo our request, is not evidence of acceptance (nor of refusal). */
    @ParameterizedTest @MethodSource("malformedInitiationBodies")
    void malformedSuccessBodyIsIndeterminateWithDistinctReason(String body, String reason, CapturedOutput out) {
        stubInitiate(201, body);
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new Indeterminate(reason));
        assertThat(out.getAll()).containsPattern("op=initiate outcome=Indeterminate reason=" + reason + " http=201");
    }

    @ParameterizedTest @CsvSource({"49999,USD,amountPaise", "50000,USD,currency"})
    void echoMismatchIsLoggedAsErrorWithFieldNameOnly(String amount, String currency, String field, CapturedOutput out) {
        stubInitiate(201, json(q("SIM-ABC"), q(MR), amount, q(currency), q("PENDING"), q("NONE")));
        assertThat(provider.initiate(REQ, IDEM)).isEqualTo(new Indeterminate("ECHO_MISMATCH"));
        assertThat(out.getAll()).containsPattern("ERROR .*op=initiate outcome=Indeterminate reason=ECHO_MISMATCH http=201 field=" + field + "(\\R|$)")
            .doesNotContain("49999").doesNotContain("USD").doesNotContain("50000");
    }

    @Test void unreadableBodyLogsHttpStatusAndCauseChain(CapturedOutput out) {
        stubInitiate(201, payment("500.5", "PENDING", "NONE"));
        provider.initiate(REQ, IDEM);
        assertThat(out.getAll()).containsPattern("WARN .*reason=UNREADABLE_BODY http=201 cause=RestClientException>HttpMessageNotReadableException>")
            .doesNotContain("500.5");
    }

    @ParameterizedTest @NullSource @ValueSource(strings = {"", "short", "has space-0001", "ps_key_0001", "k123456789012345678901234567890123456789012345678901234567890abcd"})
    void invalidIdempotencyKeyIsAProgrammingErrorNotIndeterminate(String key) {
        assertThatIllegalArgumentException().isThrownBy(() -> provider.initiate(REQ, key)).withMessageContaining("idempotencyKey");
        assertThat(PROVIDER.getAllServeEvents()).isEmpty();
    }

    @Test void nullRequestFieldsAreProgrammingErrors() {
        assertThatNullPointerException().isThrownBy(() -> provider.initiate(null, IDEM));
        assertThatNullPointerException().isThrownBy(() -> provider.initiate(new ProviderPaymentRequest(null, 50_000, "INR"), IDEM));
        assertThatNullPointerException().isThrownBy(() -> provider.initiate(new ProviderPaymentRequest(MR, 50_000, null), IDEM));
        assertThatNullPointerException().isThrownBy(() -> provider.lookup(null));
        assertThat(PROVIDER.getAllServeEvents()).isEmpty();
    }

    @Test void refusesToRunInsideATransaction() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> provider.initiate(REQ, IDEM))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> provider.lookup(MR))).isInstanceOf(IllegalStateException.class);
        assertThat(PROVIDER.getAllServeEvents()).isEmpty();
    }

    // ---- lookup ----

    @Test void lookupMapsFoundNotFoundAndUnavailable() {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SUCCEEDED", "NONE"))));
        var found = (LookupResult.Found) provider.lookup(MR);
        assertThat(found.snapshot()).isEqualTo(new ProviderPaymentSnapshot("SIM-ABC", MR, 50_000, "INR", ProviderStatus.SUCCEEDED, RecoveryEvidence.NONE));
        PROVIDER.verify(getRequestedFor(urlEqualTo(PATH)).withHeader("Authorization", equalTo("Bearer " + KEY)));

        PROVIDER.stubFor(get("/sim/v1/payments/missing0").willReturn(notFound()));
        assertThat(provider.lookup("missing0")).isInstanceOf(LookupResult.NotFound.class);
        PROVIDER.stubFor(get("/sim/v1/payments/down0000").willReturn(serverError()));
        assertThat(provider.lookup("down0000")).isEqualTo(new Unavailable("HTTP_5XX"));
    }

    @ParameterizedTest @EnumSource(RecoveryEvidence.class)
    void lookupMapsEveryKnownRecovery(RecoveryEvidence recovery) {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SUCCEEDED", recovery.name()))));
        assertThat(provider.lookup(MR)).isInstanceOfSatisfying(LookupResult.Found.class, f -> assertThat(f.snapshot().recovery()).isEqualTo(recovery));
    }

    @Test void lookupUnknownStatusIsUnknown() {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SETTLING", "NONE"))));
        assertThat(provider.lookup(MR)).isInstanceOfSatisfying(LookupResult.Found.class,
            f -> assertThat(f.snapshot().status()).isEqualTo(ProviderStatus.UNKNOWN));
    }

    @Test void lookupUnknownRecoveryIsUnavailableNotNone(CapturedOutput out) {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SUCCEEDED", "CHARGEBACK"))));
        assertThat(provider.lookup(MR)).isEqualTo(new Unavailable("UNKNOWN_RECOVERY"));
        assertThat(out.getAll()).containsPattern("WARN .*op=lookup outcome=Unavailable reason=UNKNOWN_RECOVERY http=200 recovery=CHARGEBACK");
    }

    @ParameterizedTest
    @CsvSource({"401,AUTH_REJECTED", "403,AUTH_REJECTED", "500,HTTP_5XX", "503,HTTP_5XX", "400,HTTP_4XX", "429,HTTP_4XX", "302,UNEXPECTED_STATUS"})
    void lookupNon200Non404IsUnavailable(int status, String reason) {
        PROVIDER.stubFor(get(PATH).willReturn(aResponse().withStatus(status)));
        assertThat(provider.lookup(MR)).isEqualTo(new Unavailable(reason));
    }

    @Test void lookupTimeoutIsUnavailableAndBounded() {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(payment("50000", "SUCCEEDED", "NONE")).withFixedDelay(1_500)));
        var start = Instant.now();
        assertThat(fresh(FAST).lookup(MR)).isEqualTo(new Unavailable("TIMEOUT"));
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofMillis(1_200));
    }

    @ParameterizedTest @EnumSource(value = Fault.class, names = {"CONNECTION_RESET_BY_PEER", "EMPTY_RESPONSE"})
    void lookupConnectionFaultIsUnavailable(Fault fault) {
        PROVIDER.stubFor(get(PATH).willReturn(aResponse().withFault(fault)));
        assertThat(provider.lookup(MR)).isEqualTo(new Unavailable("IO"));
    }

    static Stream<Arguments> malformedLookupBodies() {
        return Stream.of(
            arguments(payment(q("50000"), "SUCCEEDED", "NONE"), "UNREADABLE_BODY"),
            arguments(payment("500.5", "SUCCEEDED", "NONE"), "UNREADABLE_BODY"),
            arguments(payment("null", "SUCCEEDED", "NONE"), "MISSING_FIELD"),
            arguments(json(q("SIM-ABC"), q(MR), "50000", q("INR"), q("SUCCEEDED"), null), "MISSING_FIELD"),
            arguments(json(q("SIM-ABC"), q(MR), "50000", q("INR"), q("SUCCEEDED"), "null"), "MISSING_FIELD"),
            arguments(json(q("SIM-ABC"), q(MR), "50000", null, q("SUCCEEDED"), q("NONE")), "MISSING_FIELD"),
            arguments(json(q("SIM-ABC"), q(MR), "50000", "null", q("SUCCEEDED"), q("NONE")), "MISSING_FIELD"),
            arguments(json(null, q(MR), "50000", q("INR"), q("SUCCEEDED"), q("NONE")), "MISSING_FIELD"),
            arguments(json("null", q(MR), "50000", q("INR"), q("SUCCEEDED"), q("NONE")), "MISSING_FIELD"),
            arguments(json(q(""), q(MR), "50000", q("INR"), q("SUCCEEDED"), q("NONE")), "MISSING_FIELD"),
            arguments(json(q("SIM-ABC"), q("22222222-2222-3333-4444-555555555555"), "50000", q("INR"), q("SUCCEEDED"), q("NONE")), "ECHO_MISMATCH"));
    }

    @ParameterizedTest @MethodSource("malformedLookupBodies")
    void lookupMalformedBodyIsUnavailableWithDistinctReason(String body, String reason) {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(body)));
        assertThat(provider.lookup(MR)).isEqualTo(new Unavailable(reason));
    }

    @Test void lookupOfAnotherPaymentIsAnErrorLoggedEchoMismatch(CapturedOutput out) {
        PROVIDER.stubFor(get(PATH).willReturn(okJson(json(q("SIM-ABC"), q("22222222-2222-3333-4444-555555555555"), "50000", q("INR"), q("SUCCEEDED"), q("NONE")))));
        assertThat(provider.lookup(MR)).isEqualTo(new Unavailable("ECHO_MISMATCH"));
        assertThat(out.getAll()).containsPattern("ERROR .*op=lookup outcome=Unavailable reason=ECHO_MISMATCH http=200 field=merchantReference")
            .doesNotContain("22222222");
    }

    @Test void lookupNotJsonIsUnavailable() {
        PROVIDER.stubFor(get(PATH).willReturn(ok("<html>proxy</html>").withHeader("Content-Type", "text/html")));
        assertThat(provider.lookup(MR)).isEqualTo(new Unavailable("UNREADABLE_BODY"));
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

    @Test void probesAreExemptFromTheTransactionGuard() {
        PROVIDER.stubFor(get("/sim/v1/health").willReturn(okJson("{\"status\":\"UP\"}")));
        Boolean ok = tx.execute(s -> provider.probeHealth().ok());
        assertThat(ok).isTrue();
    }

    @Test void probeTimeoutIsNotOkWithMeasuredLatency() {
        PROVIDER.stubFor(get("/sim/v1/merchant/ping").willReturn(okJson("{\"status\":\"UP\"}").withFixedDelay(1_500)));
        var p = fresh(FAST).probeMerchant();
        assertThat(p.ok()).isFalse();
        assertThat(p.latencyMs()).isBetween(250L, 1_200L);
    }
}
