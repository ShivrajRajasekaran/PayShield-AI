package com.payshield.webhook;

import static com.payshield.webhook.WebhookSignatureVerifier.Result.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payshield.support.TestWebhooks;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class WebhookSignatureVerifierTest {
    static final byte[] BODY = "{\"eventId\":\"evt_test_1\",\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);
    /** Same vector as simulator WebhookSignerTest: proves the two modules sign/verify identically. */
    static final String VECTOR = "t=1764230400,v1=ca9169e8d4c26c2b4de9066a39f38cf790f4a02b2de600f3e2fa739645bb6615";
    static final String SIG_HEX = VECTOR.substring(VECTOR.indexOf("v1=") + 3);
    static final Instant NOW = Instant.ofEpochSecond(1764230400L + 10);
    final WebhookSignatureVerifier v = new WebhookSignatureVerifier(List.of("whsec_test_vector_0001"), Duration.ofSeconds(300));

    @Test void acceptsTheCrossModuleVector() { assertThat(v.verify(VECTOR, BODY, NOW)).isEqualTo(VALID); }

    @Test void helperMatchesTheVector() { assertThat(TestWebhooks.sign("whsec_test_vector_0001", 1764230400L, BODY)).isEqualTo(VECTOR); }

    @Test void aSingleChangedByteIsAMismatch() {
        byte[] tampered = BODY.clone();
        tampered[tampered.length - 2] ^= 1;
        assertThat(v.verify(VECTOR, tampered, NOW)).isEqualTo(SIGNATURE_MISMATCH);
    }

    @Test void theTimestampIsBoundToTheBody() {
        assertThat(v.verify("t=1764230401,v1=" + SIG_HEX, BODY, NOW)).isEqualTo(SIGNATURE_MISMATCH);
    }

    @Test void replayOutsideTheToleranceIsStaleInEitherDirection() {
        assertThat(v.verify(VECTOR, BODY, NOW.plusSeconds(291))).isEqualTo(STALE_TIMESTAMP);
        assertThat(v.verify(VECTOR, BODY, NOW.plusSeconds(290))).isEqualTo(VALID);           // exactly 300 s old
        assertThat(v.verify(VECTOR, BODY, NOW.minusSeconds(311))).isEqualTo(STALE_TIMESTAMP); // from the future
    }

    @Test void malformedHeaders() {
        for (String h : new String[] {null, "", "garbage", "t=1764230400", "v1=" + SIG_HEX, "t=abc,v1=" + SIG_HEX,
                                      "t=1764230400,v1=zz", "t=1764230400,v1=abc", "t=1,t=2,v1=" + SIG_HEX, "x".repeat(2000)})
            assertThat(v.verify(h, BODY, NOW)).as(String.valueOf(h)).isEqualTo(MALFORMED);
    }

    @Test void aWrongLengthSignatureIsAMismatchNotAnError() {
        assertThat(v.verify("t=1764230400,v1=00", BODY, NOW)).isEqualTo(SIGNATURE_MISMATCH);
    }

    @Test void rotationAcceptsEitherConfiguredSecret() {
        var rotating = new WebhookSignatureVerifier(List.of("whsec_old_old_old_old_old_old_old_old", "whsec_test_vector_0001"), Duration.ofSeconds(300));
        assertThat(rotating.verify(VECTOR, BODY, NOW)).isEqualTo(VALID);
    }

    @Test void anyOfSeveralV1SignaturesMayMatchAndUnknownSchemesAreIgnored() {
        assertThat(v.verify("t=1764230400,v0=dead,v1=" + "00".repeat(32) + ",v1=" + SIG_HEX, BODY, NOW)).isEqualTo(VALID);
    }

    @Test void blankSecretsAreRefused() {
        assertThatThrownBy(() -> new WebhookSignatureVerifier(List.of(" ", ""), Duration.ofSeconds(300))).isInstanceOf(IllegalStateException.class);
    }
}
