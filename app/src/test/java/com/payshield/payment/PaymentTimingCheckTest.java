package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.payshield.payment.provider.SimUpiProperties;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class PaymentTimingCheckTest {
    static final String KEY = "test-sim-api-key-000000000000000000";

    static SimUpiProperties provider(Duration connect, Duration read) { return new SimUpiProperties(URI.create("http://localhost:8090"), KEY, connect, read); }
    static PaymentProperties grace(Duration grace) { return new PaymentProperties(null, null, null, grace); }

    @Test void defaultsAreConsistent() {
        assertThatCode(() -> new PaymentTimingCheck(grace(null), provider(null, null))).doesNotThrowAnyException();   // 10 s >= 2 x (1 s + 3 s)
    }

    @Test void graceOfExactlyTwiceTheProviderDeadlineIsAccepted() {
        assertThatCode(() -> new PaymentTimingCheck(grace(Duration.ofSeconds(8)), provider(Duration.ofSeconds(1), Duration.ofSeconds(3))))
            .doesNotThrowAnyException();
    }

    /** A re-send lease shorter than the provider call itself would let a second verifier re-send while the first still waits. */
    @Test void graceShorterThanTwiceTheProviderDeadlineRefusesToStart() {
        assertThatIllegalStateException()
            .isThrownBy(() -> new PaymentTimingCheck(grace(Duration.ofSeconds(10)), provider(Duration.ofSeconds(2), Duration.ofSeconds(4))))
            .withMessageContaining("payshield.payment.not-found-grace")
            .withMessageContaining("payshield.provider.simupi.connect-timeout")
            .withMessageContaining("payshield.provider.simupi.read-timeout")
            .withMessageNotContaining(KEY);
    }
}
