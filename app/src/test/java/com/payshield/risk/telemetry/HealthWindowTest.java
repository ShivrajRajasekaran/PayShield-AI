package com.payshield.risk.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class HealthWindowTest {
    static final Instant T = Instant.parse("2026-11-27T10:00:00Z");

    @Test void p95ErrorRateConsecutiveFailuresAndAge() {
        var w = new HealthWindow(Duration.ofMinutes(5));
        for (int i = 0; i < 20; i++) w.record(T.plusSeconds(i * 5L), 100 + i, true);
        w.record(T.plusSeconds(100), 5_000, false); w.record(T.plusSeconds(105), 5_000, false); w.record(T.plusSeconds(110), 5_000, false);
        Instant now = T.plusSeconds(112);
        assertThat(w.p95LatencyMs(now)).hasValue(5_000);
        assertThat(w.errorRate(now, Duration.ofSeconds(60)).orElseThrow()).isCloseTo(3 / 12.0, within(1e-9));
        assertThat(w.consecutiveFailures()).isEqualTo(3);
        assertThat(w.ageMs(now)).isEqualTo(2_000);
    }

    @Test void anEmptyWindowIsUnknownNotHealthy() {
        var w = new HealthWindow(Duration.ofMinutes(5));
        assertThat(w.p95LatencyMs(T)).isEmpty();
        assertThat(w.errorRate(T, Duration.ofMinutes(1))).isEmpty();
        assertThat(w.ageMs(T)).isEqualTo(Long.MAX_VALUE);
    }

    @Test void oldSamplesExpire() {
        var w = new HealthWindow(Duration.ofMinutes(5));
        w.record(T, 9_000, true);
        w.record(T.plusSeconds(400), 100, true);
        assertThat(w.p95LatencyMs(T.plusSeconds(400))).hasValue(100);
    }

    @Test void aSuccessEndsTheFailureStreak() {
        var w = new HealthWindow(Duration.ofMinutes(5));
        w.record(T, 5_000, false); w.record(T.plusSeconds(5), 5_000, false); w.record(T.plusSeconds(10), 90, true);
        assertThat(w.consecutiveFailures()).isZero();
    }
}
