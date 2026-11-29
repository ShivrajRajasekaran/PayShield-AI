package com.payshield.mltraining.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Leakage guards: a window may only contain outcomes the merchant could already know at query time. */
class TelemetryObserverTest {
    static final Instant T0 = Instant.parse("2026-01-05T10:00:00Z");
    final TelemetryObserver obs = new TelemetryObserver(Duration.ofSeconds(60));

    @Test void confirmationDelayRateIgnoresPaymentsStillWithinTheirDeadline() {
        for (int i = 0; i < 10; i++) obs.recordPayment(T0.plusSeconds(i), false, i % 2 == 0);
        assertThat(obs.confirmationDelayRate15m(T0.plusSeconds(30))).isEmpty();                 // no deadline has passed yet
        assertThat(obs.confirmationDelayRate15m(T0.plusSeconds(65))).hasValue(0.5);             // only 0..5 resolved: 3 of 6 delayed
    }

    @Test void providerTimeoutRateIgnoresInitiationsYoungerThanTheReadTimeout() {
        for (int i = 0; i < 10; i++) obs.recordPayment(T0.plusSeconds(i), true, false);
        assertThat(obs.providerTimeoutRate5m(T0.plusSeconds(6))).isEmpty();                    // only payments 0..3 are ≥ 3 s old
        assertThat(obs.providerTimeoutRate5m(T0.plusSeconds(7)).orElseThrow()).isEqualTo(1.0);  // 0..4: five observations
    }

    @Test void providerLatencyNeedsFiveProbesAndMerchantErrorRateCountsFailures() {
        for (int i = 0; i < 4; i++) obs.recordProvider(T0.plusSeconds(5L * i), 250, true);
        assertThat(obs.providerP95()).isEmpty();
        obs.recordProvider(T0.plusSeconds(20), 900, true);
        assertThat(obs.providerP95()).hasValue(900);
        obs.recordMerchant(T0, 100, true); obs.recordMerchant(T0.plusSeconds(5), 100, false);
        assertThat(obs.merchantErrorRate()).isEqualTo(0.5);
        assertThat(obs.telemetryAgeMs(T0.plusSeconds(7))).isEqualTo(2_000);
    }

    @Test void probesOlderThanFiveMinutesExpire() {
        obs.recordMerchant(T0, 9_000, true);
        obs.recordMerchant(T0.plus(Duration.ofMinutes(6)), 100, true);
        assertThat(obs.merchantP95()).isEqualTo(100);
    }
}
