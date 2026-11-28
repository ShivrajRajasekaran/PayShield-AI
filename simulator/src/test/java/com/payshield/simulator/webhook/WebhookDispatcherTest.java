package com.payshield.simulator.webhook;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.payshield.simulator.config.SimProperties;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class WebhookDispatcherTest {
    static final String SECRET = "whsec_test_primary_00000000000000000", PATH = "/api/v1/webhooks/simupi";
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-27T08:00:00Z"), ZoneOffset.UTC);
    @RegisterExtension static WireMockExtension receiver = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    WebhookDispatcher dispatcher;
    final WebhookEvent event = new WebhookEvent("evt_dispatch_1", "payment.succeeded", CLOCK.instant(),
        new WebhookEvent.Data("SIM-ABCDEFGHJK", "ref-1", 50_000, "INR", "SUCCEEDED", "NONE"));

    @BeforeEach void setUp() {
        var props = new SimProperties("k".repeat(32), null, URI.create(receiver.baseUrl() + PATH), SECRET, 1, 0.01, null, null, null, null, null, null);
        dispatcher = new WebhookDispatcher(RestClient.builder(), JsonMapper.builder().build(), props, CLOCK);
    }

    List<LoggedRequest> deliveries() { return receiver.findAll(postRequestedFor(urlEqualTo(PATH))); }

    void assertSignedIdentically(List<LoggedRequest> requests) {
        byte[] first = requests.getFirst().getBody();
        assertThat(requests).allSatisfy(r -> {
            assertThat(r.getBody()).isEqualTo(first);
            assertThat(r.getHeader("PayShield-Signature")).isEqualTo(WebhookSigner.header(SECRET, CLOCK.instant().getEpochSecond(), r.getBody()));
        });
    }

    @Test void retriesA5xxUntilDelivered() {
        receiver.stubFor(post(PATH).inScenario("flaky").whenScenarioStateIs(STARTED).willReturn(serverError()).willSetStateTo("up"));
        receiver.stubFor(post(PATH).inScenario("flaky").whenScenarioStateIs("up").willReturn(ok()));
        dispatcher.send(event, SECRET);
        assertThat(deliveries()).hasSize(2);
        assertSignedIdentically(deliveries());
    }

    @Test void retriesAnIoFailureUntilDelivered() {
        receiver.stubFor(post(PATH).inScenario("reset").whenScenarioStateIs(STARTED).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)).willSetStateTo("up"));
        receiver.stubFor(post(PATH).inScenario("reset").whenScenarioStateIs("up").willReturn(ok()));
        dispatcher.send(event, SECRET);
        assertThat(deliveries()).hasSize(2);
    }

    @Test void neverRetriesA4xx() {
        receiver.stubFor(post(PATH).willReturn(badRequest()));
        dispatcher.send(event, SECRET);
        assertThat(deliveries()).hasSize(1);
    }

    @Test void givesUpAfterThreeRetries() {
        receiver.stubFor(post(PATH).willReturn(serviceUnavailable()));
        dispatcher.send(event, SECRET);
        assertThat(deliveries()).hasSize(4);
        assertSignedIdentically(deliveries());
    }

    /** decisions.md trip-wire: bounded concurrency, so a callback storm cannot open unbounded connections to the merchant. */
    @Test void concurrentDeliveriesAreBoundedByThePermitCount() throws Exception {
        var props = new SimProperties("k".repeat(32), null, URI.create(receiver.baseUrl() + PATH), SECRET, 1, 0.01, null, null, null, null, null, null);
        var bounded = new WebhookDispatcher(RestClient.builder(), JsonMapper.builder().build(), props, CLOCK, 2);
        receiver.stubFor(post(PATH).willReturn(ok().withFixedDelay(300)));
        long start = System.nanoTime();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 6; i++) pool.execute(() -> bounded.send(event, SECRET));
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("6 deliveries, 2 at a time, 300 ms each").isGreaterThanOrEqualTo(Duration.ofMillis(850));
        assertThat(deliveries()).hasSize(6);
    }

    /** decisions.md trip-wire: ±20 % jitter so retries of many payments do not arrive in lock-step. */
    @Test void backoffIsJitteredWithinTwentyPercent() {
        assertThat(WebhookDispatcher.jittered(Duration.ofSeconds(10), 0.0)).isEqualTo(Duration.ofSeconds(8));
        assertThat(WebhookDispatcher.jittered(Duration.ofSeconds(10), 0.5)).isEqualTo(Duration.ofSeconds(10));
        assertThat(WebhookDispatcher.jittered(Duration.ofSeconds(10), 0.999_999)).isLessThan(Duration.ofSeconds(12)).isGreaterThan(Duration.ofMillis(11_999));
    }

    @Test void sendsAmountAsAJsonInteger() {
        receiver.stubFor(post(PATH).willReturn(ok()));
        dispatcher.send(event, SECRET);
        assertThat(deliveries().getFirst().getBodyAsString()).contains("\"amountPaise\":50000").doesNotContain("50000.0");
        assertThat(deliveries().getFirst().getHeader("Content-Type")).startsWith("application/json");
    }
}
