package com.payshield.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

/** D4 layer 3 under the chaos profile. The seeded schedule is empty here (sim.chaos-horizon=0s): only injected episodes act. */
@ActiveProfiles("chaos")
class ChaosProfileTest extends SimulatorTestBase {
    @BeforeEach void clearInjected() { assertThat(admin(ADMIN_TOKEN).delete().uri("/sim/admin/episodes").retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT); }

    ResponseEntity<Map> inject(String type, String duration, double severity) {
        return admin(ADMIN_TOKEN).post().uri("/sim/admin/episodes").contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("type", type, "duration", duration, "severity", severity)).retrieve().toEntity(Map.class);
    }
    Map<?, ?> conditions() { return (Map<?, ?>) admin(ADMIN_TOKEN).get().uri("/sim/admin/conditions").retrieve().body(Map.class).get("conditions"); }
    Duration timed(Runnable r) { long t = System.nanoTime(); r.run(); return Duration.ofNanos(System.nanoTime() - t); }
    HttpStatus get(String path) { return HttpStatus.valueOf(client(KEY).get().uri(path).retrieve().toBodilessEntity().getStatusCode().value()); }

    @Test void adminRoutesRequireTheAdminTokenNotTheApiKey() {
        assertThat(admin(null).get().uri("/sim/admin/episodes").retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(admin("wrong-admin-token-000000000000000000").get().uri("/sim/admin/episodes").retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(client(KEY).get().uri("/sim/admin/episodes").retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(admin(ADMIN_TOKEN).get().uri("/sim/admin/episodes").retrieve().toEntity(List.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @ParameterizedTest @ValueSource(strings = {"/sim/%61dmin/episodes", "//sim/admin/episodes", "/sim/./admin/episodes", "/sim/admin/episodes;x=1"})
    void encodedOrUnnormalisedPathsCannotSkipAdminAuth(String rawPath) throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + rawPath)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(res.statusCode()).isNotEqualTo(200);
        }
    }

    @Test void anInjectedEpisodeDegradesConditionsAndTheMatchingProbeUntilCleared() {
        assertThat(conditions().get("merchantLatencyFactor")).isEqualTo(1.0);
        var e = inject("MERCHANT_LATENCY", "PT1M", 1.0);
        assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(((Number) e.getBody().get("id")).longValue()).isNegative();             // injected ids never collide with seeded ones
        assertThat(conditions().get("merchantLatencyFactor")).isEqualTo(10.0);
        assertThat(admin(ADMIN_TOKEN).get().uri("/sim/admin/episodes").retrieve().body(List.class)).hasSize(1);
        assertThat(timed(() -> get("/sim/v1/merchant/ping"))).isGreaterThanOrEqualTo(Duration.ofMillis(300));   // 120 ms × 10 × jitter

        clearInjected();
        assertThat(conditions().get("merchantLatencyFactor")).isEqualTo(1.0);
        assertThat(timed(() -> get("/sim/v1/merchant/ping"))).isLessThan(Duration.ofMillis(1_000));
    }

    @Test void merchantErrorsFailSomeButNotAllPings() {
        inject("MERCHANT_ERRORS", "PT1M", 1.0);                                             // 60 % error rate
        var statuses = IntStream.range(0, 20).mapToObj(i -> get("/sim/v1/merchant/ping")).toList();
        assertThat(statuses).contains(HttpStatus.SERVICE_UNAVAILABLE).contains(HttpStatus.OK);
    }

    @Test void clientNetworkEpisodesSlowTheSimulatedClientPath() {
        inject("CLIENT_NETWORK", "PT1M", 1.0);                                              // 80 ms × 15
        assertThat(timed(() -> get("/sim/v1/client/ping"))).isGreaterThanOrEqualTo(Duration.ofMillis(400));
    }

    @Test void providerTimeoutBurstsHoldSomeCreateRepliesPastTheReadTimeout() {
        inject("PROVIDER_TIMEOUT_BURST", "PT1M", 1.0);                                      // 50 % of initiations
        var slow = IntStream.range(0, 12).filter(i -> timed(() -> create("ps-burst-" + (1000 + i), 10_000)).compareTo(Duration.ofMillis(300)) >= 0).count();
        assertThat(slow).isBetween(1L, 11L);
    }

    @Test void callbackLossDropsSomeWebhooksYetTheProviderRecordStaysTruthful() {
        inject("CALLBACK_LOSS", "PT1M", 1.0);                                               // 70 % lost
        var refs = IntStream.range(0, 10).mapToObj(i -> "cbloss-" + (1000 + i)).toList();
        refs.forEach(r -> create("ps-" + r, 10_000));
        // a lost callback's confirmation is ≥ 60 s (3 s scaled); allow the longest (120 s + latency, scaled) to settle
        await().atMost(Duration.ofSeconds(10)).until(() -> refs.stream().filter(r -> "SUCCEEDED".equals(lookup(r).get("status"))).count() >= 9);
        var withWebhook = refs.stream().filter(r -> !webhooks(r).isEmpty()).count();
        assertThat(withWebhook).isBetween(1L, 9L);
    }

    @Test void forcedScenarioIsHonouredUnderChaosAndUnknownNamesAreRejected() {
        var res = client(KEY).post().uri("/sim/v1/payments").header("Idempotency-Key", "ps-chaosforce-0001").header("X-Sim-Scenario", "FINAL_FAILURE")
            .contentType(MediaType.APPLICATION_JSON).body(Map.of("merchantReference", "chaosforce-0001", "amountPaise", 50_000, "currency", "INR"))
            .retrieve().toBodilessEntity();
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        await().atMost(Duration.ofSeconds(2)).until(() -> webhooks("chaosforce-0001").size() == 1);
        assertThat(webhooks("chaosforce-0001").getFirst().get("type")).isEqualTo("payment.failed");

        var unknown = client(KEY).post().uri("/sim/v1/payments").header("Idempotency-Key", "ps-chaosforce-0002").header("X-Sim-Scenario", "EXPLODE")
            .contentType(MediaType.APPLICATION_JSON).body(Map.of("merchantReference", "chaosforce-0002", "amountPaise", 50_000, "currency", "INR"))
            .retrieve().toEntity(Map.class);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(unknown.getBody()).containsEntry("error", "UNKNOWN_SCENARIO");
    }

    @ParameterizedTest @ValueSource(strings = {
        "{\"type\":\"MERCHANT_LATENCY\",\"duration\":\"PT1M\",\"severity\":1.5}",
        "{\"type\":\"MERCHANT_LATENCY\",\"duration\":\"PT1M\",\"severity\":-0.1}",
        "{\"type\":\"MERCHANT_LATENCY\",\"duration\":\"PT0S\",\"severity\":0.5}",
        "{\"type\":\"MERCHANT_LATENCY\",\"duration\":\"PT7H\",\"severity\":0.5}",
        "{\"type\":\"METEOR_STRIKE\",\"duration\":\"PT1M\",\"severity\":0.5}",
        "{\"duration\":\"PT1M\",\"severity\":0.5}",
        "{\"type\":\"MERCHANT_LATENCY\",\"severity\":0.5}",
        "{\"type\":\"MERCHANT_LATENCY\",\"duration\":\"PT1M\"}"})
    void invalidInjectionsAre400AndChangeNothing(String json) {
        var res = admin(ADMIN_TOKEN).post().uri("/sim/admin/episodes").contentType(MediaType.APPLICATION_JSON).body(json).retrieve().toBodilessEntity();
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(admin(ADMIN_TOKEN).get().uri("/sim/admin/episodes").retrieve().body(List.class)).isEmpty();
    }

    @Test void controlPanelIsServedWithAStrictCspAndCarriesNoSecret() {
        var page = admin(null).get().uri("/sim/panel").retrieve().toEntity(String.class);
        assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(page.getHeaders().getContentType().isCompatibleWith(MediaType.TEXT_HTML)).isTrue();
        assertThat(page.getHeaders().getFirst("Content-Security-Policy")).contains("default-src 'self'").contains("frame-ancestors 'none'").doesNotContain("unsafe-inline");
        assertThat(page.getBody()).contains("panel.js").doesNotContain(ADMIN_TOKEN).doesNotContain(KEY).doesNotContain("<script>");
        var js = admin(null).get().uri("/sim/panel/panel.js").retrieve().toEntity(String.class);
        assertThat(js.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(js.getBody()).contains("X-Sim-Admin-Token").doesNotContain("innerHTML").doesNotContain("localStorage");
        assertThat(admin(null).get().uri("/sim/panel/application.yml").retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
