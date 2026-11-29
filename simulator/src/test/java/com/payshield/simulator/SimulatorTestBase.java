package com.payshield.simulator;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.payshield.simulator.webhook.WebhookSigner;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared harness. Test values are inline properties, NOT a profile YAML: relaxed binding maps OS variables such as
 * SIM_API_KEY/SIM_SEED straight onto sim.api-key/sim.seed and outranks every config file, so a shell that sourced
 * scripts/dev-env.ps1 would otherwise run the suite with the developer's real keys. Inline test properties outrank the
 * environment.
 *
 * The webhook receiver is started once per JVM and never stopped: cached Spring contexts keep its URL, so a per-class
 * extension (stopped after each class, restarted on a new port) would leave later classes calling a dead port. Tests
 * isolate themselves by merchant reference instead.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "sim.api-key=" + SimulatorTestBase.KEY,
    "sim.admin-token=" + SimulatorTestBase.ADMIN_TOKEN,
    "sim.webhook-secret=" + SimulatorTestBase.WEBHOOK_SECRET,
    "sim.delay-scale=0.05",
    "sim.timeout-sleep=300ms",
    "sim.chaos-horizon=0s",          // no seeded episodes: tests inject exactly the conditions they assert on
    "sim.seed=7"})
public abstract class SimulatorTestBase {
    static final String KEY = "test-sim-api-key-000000000000000000";
    static final String ADMIN_TOKEN = "test-sim-admin-token-0000000000000000";
    static final String WEBHOOK_SECRET = "whsec_test_primary_00000000000000000";
    static final String WEBHOOK_PATH = "/api/v1/webhooks/simupi";
    static final WireMockServer APP = new WireMockServer(wireMockConfig().dynamicPort());
    static {
        APP.start();
        APP.stubFor(post(WEBHOOK_PATH).willReturn(ok()));
    }
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { r.add("sim.webhook-url", () -> APP.baseUrl() + WEBHOOK_PATH); }
    @LocalServerPort int port;

    RestClient client(String key) {
        var b = RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(s -> true, (req, res) -> {});
        return key == null ? b.build() : b.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + key).build();
    }
    RestClient admin(String token) {
        var b = RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(s -> true, (req, res) -> {});
        return token == null ? b.build() : b.defaultHeader("X-Sim-Admin-Token", token).build();
    }

    /** merchantReference = idempotency key without the "ps-" prefix. */
    ResponseEntity<Map> create(String idem, long amount) { return create(KEY, idem, amount); }
    ResponseEntity<Map> create(String key, String idem, long amount) { return create(key, idem, idem.replace("ps-", ""), amount); }
    ResponseEntity<Map> create(String key, String idem, String merchantRef, long amount) {
        return client(key).post().uri("/sim/v1/payments").header("Idempotency-Key", idem).contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("merchantReference", merchantRef, "amountPaise", amount, "currency", "INR")).retrieve().toEntity(Map.class);
    }
    HttpStatusCode createRaw(String idem, String json) {
        var req = client(KEY).post().uri("/sim/v1/payments").contentType(MediaType.APPLICATION_JSON);
        if (idem != null) req.header("Idempotency-Key", idem);
        return req.body(json).retrieve().toBodilessEntity().getStatusCode();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> lookup(String merchantRef) { return client(KEY).get().uri("/sim/v1/payments/{ref}", merchantRef).retrieve().body(Map.class); }
    HttpStatusCode lookupStatus(String merchantRef) {
        return client(KEY).get().uri("/sim/v1/payments/{ref}", merchantRef).retrieve().toBodilessEntity().getStatusCode();
    }

    /** This payment's webhook deliveries, oldest first. */
    static List<LoggedRequest> deliveries(String merchantRef) {
        return APP.findAll(postRequestedFor(urlEqualTo(WEBHOOK_PATH)).withRequestBody(containing("\"merchantReference\":\"" + merchantRef + "\"")))
            .stream().sorted(Comparator.comparing(LoggedRequest::getLoggedDate)).toList();
    }
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> webhooks(String merchantRef) {
        return deliveries(merchantRef).stream().map(r -> (Map<String, Object>) JSON.readValue(r.getBody(), Map.class)).toList();
    }
    static boolean validSignature(LoggedRequest r) {
        String header = r.getHeader("PayShield-Signature");
        long t = Long.parseLong(header.substring(2, header.indexOf(',')));
        return header.equals(WebhookSigner.header(WEBHOOK_SECRET, t, r.getBody()));
    }

    static void sleep(Duration d) {
        try { Thread.sleep(d); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
    }
}
