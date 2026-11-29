package com.payshield.simulator;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.payshield.simulator.webhook.WebhookSigner;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.*;
import tools.jackson.databind.json.JsonMapper;

class HealthyFlowTest extends SimulatorTestBase {
    @Test void healthyPaymentIsAcceptedThenSucceedsWithSignedWebhook() {
        var res = create(KEY, "ps-11111111-aaaa", 50_000);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(res.getBody()).containsEntry("status", "PENDING");

        // other tests' payments also call back to this WireMock, so select this payment's delivery by its merchant reference
        var mine = postRequestedFor(urlEqualTo("/api/v1/webhooks/simupi")).withRequestBody(containing("\"merchantReference\":\"11111111-aaaa\""));
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> APP.verify(1, mine));
        var delivered = APP.findAll(mine).getFirst();
        String header = delivered.getHeader("PayShield-Signature");
        long t = Long.parseLong(header.substring(2, header.indexOf(',')));
        assertThat(header).isEqualTo(WebhookSigner.header("whsec_test_primary_00000000000000000", t, delivered.getBody()));
        assertThat(delivered.getBodyAsString()).contains("\"type\":\"payment.succeeded\"").contains("\"amountPaise\":50000");

        var event = JsonMapper.builder().build().readTree(delivered.getBody());
        assertThat(event.get("eventId").asString()).startsWith("evt_");
        assertThat(event.get("occurredAt").asString()).isNotBlank();
        var data = event.get("data");
        assertThat(data.get("amountPaise").isIntegralNumber()).isTrue();
        assertThat(data.get("providerReference").asString()).isEqualTo(res.getBody().get("providerReference"));
        assertThat(data.get("currency").asString()).isEqualTo("INR");
        assertThat(data.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(data.get("recovery").asString()).isEqualTo("NONE");

        var lookup = client(KEY).get().uri("/sim/v1/payments/{ref}", "11111111-aaaa").retrieve().toEntity(Map.class);
        assertThat(lookup.getBody()).containsEntry("status", "SUCCEEDED");
    }

    /** Task 3.7: the app's correlation id on create is echoed, and the payment's later webhook carries it back to the app. */
    @Test void theCreatingRequestsCorrelationIdTravelsOnItsWebhook() {
        String ref = "corr-" + java.util.UUID.randomUUID();
        var res = client(KEY).post().uri("/sim/v1/payments").header("Idempotency-Key", "ps-" + ref).header("X-Correlation-Id", "app-cid-12345678")
            .contentType(MediaType.APPLICATION_JSON).body(Map.of("merchantReference", ref, "amountPaise", 50_000, "currency", "INR"))
            .retrieve().toBodilessEntity();
        assertThat(res.getHeaders().getFirst("X-Correlation-Id")).isEqualTo("app-cid-12345678");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(deliveries(ref)).isNotEmpty());
        assertThat(deliveries(ref).getFirst().getHeader("X-Correlation-Id")).isEqualTo("app-cid-12345678");

        var bad = client(KEY).get().uri("/sim/v1/payments/{r}", ref).header("X-Correlation-Id", "<script>").retrieve().toBodilessEntity();
        assertThat(bad.getHeaders().getFirst("X-Correlation-Id")).matches("[0-9a-f-]{36}");     // replaced, never reflected
    }

    @Test void sameIdempotencyKeyReplaysAndDifferentBodyConflicts() {
        var first = create(KEY, "ps-22222222-bbbb", 50_000);
        var again = create(KEY, "ps-22222222-bbbb", 50_000);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody().get("providerReference")).isEqualTo(first.getBody().get("providerReference"));
        assertThat(create(KEY, "ps-22222222-bbbb", 60_000).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test void sameMerchantReferenceUnderADifferentKeyConflictsAndKeepsTheFirstPayment() {
        var first = create(KEY, "ps-44444444-dddd", "ref-44444444", 50_000);
        assertThat(create(KEY, "ps-44444444-eeee", "ref-44444444", 50_000).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        var lookup = client(KEY).get().uri("/sim/v1/payments/{ref}", "ref-44444444").retrieve().toEntity(Map.class);
        assertThat(lookup.getBody()).containsEntry("providerReference", first.getBody().get("providerReference"));
    }

    @Test void concurrentCreatesWithTheSameKeyMakeOnePayment() throws Exception {
        var start = new CountDownLatch(1);
        List<ResponseEntity<Map>> results;
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> { start.await(); return create(KEY, "ps-55555555-ffff", 70_000); })).toList();
            start.countDown();
            results = futures.stream().map(f -> { try { return f.get(); } catch (Exception e) { throw new IllegalStateException(e); } }).toList();
        }
        assertThat(results).filteredOn(r -> r.getStatusCode() == HttpStatus.CREATED).hasSize(1);
        assertThat(results).filteredOn(r -> r.getStatusCode() == HttpStatus.OK).hasSize(7);
        assertThat(results.stream().map(r -> r.getBody().get("providerReference")).distinct()).hasSize(1);
    }

    @Test void missingIdempotencyKeyIs400() {
        assertThat(createRaw(null, "{\"merchantReference\":\"ref-66666666\",\"amountPaise\":100,\"currency\":\"INR\"}")).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @ParameterizedTest @ValueSource(strings = {"short", "ps-has space-0000", "ps_underscore_0000", "ps-" + "a123456789a123456789a123456789a123456789a123456789a123456789xy"})
    void malformedIdempotencyKeyIs400(String key) {
        assertThat(createRaw(key, "{\"merchantReference\":\"ref-77777777\",\"amountPaise\":100,\"currency\":\"INR\"}")).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @ParameterizedTest @ValueSource(strings = {
        "{\"merchantReference\":\"  \",\"amountPaise\":100,\"currency\":\"INR\"}",
        "{\"amountPaise\":100,\"currency\":\"INR\"}",
        "{\"merchantReference\":\"ref-88888888\",\"amountPaise\":0,\"currency\":\"INR\"}",
        "{\"merchantReference\":\"ref-88888888\",\"amountPaise\":-5,\"currency\":\"INR\"}",
        "{\"merchantReference\":\"ref-88888888\",\"currency\":\"INR\"}",
        "{\"merchantReference\":\"ref-88888888\",\"amountPaise\":500.5,\"currency\":\"INR\"}",
        "{\"merchantReference\":\"ref-88888888\",\"amountPaise\":\"50000\",\"currency\":\"INR\"}",
        "{\"merchantReference\":\"ref-88888888\",\"amountPaise\":100,\"currency\":\"USD\"}",
        "{\"merchantReference\":\"ref-88888888\",\"amountPaise\":100}",
        // a reference that cannot round-trip through GET /payments/{ref} must never be accepted
        "{\"merchantReference\":\"a/b-12345678\",\"amountPaise\":100,\"currency\":\"INR\"}",
        "{\"merchantReference\":\"abc?1234567\",\"amountPaise\":100,\"currency\":\"INR\"}",
        "{\"merchantReference\":\"abc1234\",\"amountPaise\":100,\"currency\":\"INR\"}",
        "{\"merchantReference\":\"a123456789a123456789a123456789a123456789a123456789a123456789xyzab\",\"amountPaise\":100,\"currency\":\"INR\"}",
        "{\"merchantReference\":\"ref-88888888\",\"amountPaise\":",
    })
    void invalidBodyIs400(String json) {
        assertThat(createRaw("ps-" + java.util.UUID.randomUUID(), json)).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test void rejectsMissingOrWrongApiKey() {
        assertThat(create("wrong-key-000000000000000000000000000", "ps-33333333-cccc", 50_000).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(create(null, "ps-33333333-cccc", 50_000).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @ParameterizedTest @ValueSource(strings = {"/sim/v1/health", "/sim/v1/merchant/ping", "/sim/v1/client/ping", "/sim/v1/payments/11111111-aaaa"})
    void everySimEndpointRequiresTheBearerKey(String path) {
        assertThat(client(null).get().uri(path).retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(client("wrong-key-000000000000000000000000000").get().uri(path).retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(client(KEY.substring(0, KEY.length() - 1)).get().uri(path).retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @ParameterizedTest @ValueSource(strings = {"/sim/v1/health", "/sim/v1/merchant/ping", "/sim/v1/client/ping"})
    void probesAnswerUpWithTheBearerKey(String path) {
        var res = client(KEY).get().uri(path).retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).containsEntry("status", "UP");
    }

    @ParameterizedTest @ValueSource(strings = {"/%73im/v1/health", "/sim/v1/%68ealth", "//sim/v1/health", "/sim/./v1/health", "/sim/v1/health;x=1"})
    void encodedOrUnnormalisedPathsCannotSkipAuth(String rawPath) throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + rawPath)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(res.statusCode()).isNotEqualTo(200);
            assertThat(res.body()).doesNotContain("UP");
        }
    }

    @Test void actuatorHealthNeedsNoKey() {
        var res = client(null).get().uri("/actuator/health").retrieve().toEntity(Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).containsEntry("status", "UP");
    }

    @Test void unknownReferenceIs404() {
        assertThat(client(KEY).get().uri("/sim/v1/payments/nope").retrieve().toEntity(Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    /** D4: fault control exists only under the chaos profile; outside it the routes are simply absent. */
    @ParameterizedTest @ValueSource(strings = {"/sim/admin/episodes", "/sim/admin/conditions", "/sim/panel"})
    void chaosOnlyRoutesDoNotExistByDefault(String path) {
        assertThat(admin(ADMIN_TOKEN).get().uri(path).retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test void forcedScenarioHeaderIsIgnoredOutsideChaosAndTest() {
        var res = client(KEY).post().uri("/sim/v1/payments").header("Idempotency-Key", "ps-forced-0001").header("X-Sim-Scenario", "FINAL_FAILURE")
            .contentType(MediaType.APPLICATION_JSON).body(Map.of("merchantReference", "forced-0001", "amountPaise", 50_000, "currency", "INR"))
            .retrieve().toBodilessEntity();
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        await().atMost(Duration.ofSeconds(3)).until(() -> "SUCCEEDED".equals(lookup("forced-0001").get("status")));
    }
}