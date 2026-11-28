package com.payshield.simulator.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** Shared vector: the app's verifier test (Task 3.1) asserts the SAME value. Computed 2026-11-27. */
class WebhookSignerTest {
    @Test void matchesKnownVector() {
        byte[] body = "{\"eventId\":\"evt_test_1\",\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(WebhookSigner.header("whsec_test_vector_0001", 1764230400L, body))
            .isEqualTo("t=1764230400,v1=ca9169e8d4c26c2b4de9066a39f38cf790f4a02b2de600f3e2fa739645bb6615");
    }
}
