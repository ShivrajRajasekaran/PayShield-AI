package com.payshield.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.risk.telemetry.ClientProbe;
import com.payshield.risk.telemetry.HealthWindows;
import com.payshield.riskmodel.ReasonCode;
import com.payshield.support.IntegrationTestBase;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class HealthFeatureCollectorIT extends IntegrationTestBase {
    @Autowired HealthFeatureCollector collector; @Autowired HealthWindows windows;
    static final ClientProbe CLIENT = new ClientProbe(List.of(80L, 90L, 85L), 0, 3);

    /**
     * Other ITs leave payment_attempts initiated around wall-clock "now" in the shared database; a day earlier no attempt
     * exists, so provider-stat windows are empty by construction whatever ran before this class.
     */
    @BeforeEach void clear() { windows.clear(); clock.advance(Duration.ofDays(-1)); }

    void healthyProbes() {
        for (int i = 12; i >= 0; i--) {
            windows.merchant().record(clock.instant().minusSeconds(i * 5L), 120, true);
            windows.provider().record(clock.instant().minusSeconds(i * 5L), 250, true);
        }
    }

    @Test void freshProbesGiveCompleteMerchantAndClientFeatures() {
        healthyProbes();
        var c = collector.collect(50_000, CLIENT, clock.instant());
        assertThat(c.hardOutage()).isFalse();
        var f = c.features().orElseThrow();
        assertThat(f.merchantLatencyP95Ms()).isEqualTo(120);
        assertThat(f.clientRttP95Ms()).isEqualTo(90);
        assertThat(f.providerLatencyP95Ms()).isEqualTo(250);
        assertThat(f.amountPaise()).isEqualTo(50_000);
        assertThat(c.raw()).containsKey("merchantAgeMs");
    }

    @Test void staleTelemetryIsReportedNotScored() {
        healthyProbes();
        clock.advance(Duration.ofSeconds(20));
        var c = collector.collect(50_000, CLIENT, clock.instant());
        assertThat(c.features()).isEmpty();
        assertThat(c.issues()).contains(ReasonCode.TELEMETRY_STALE);
    }

    @Test void noProbesAtAllIsMissingTelemetry() {
        var c = collector.collect(50_000, CLIENT, clock.instant());
        assertThat(c.features()).isEmpty();
        assertThat(c.issues()).containsExactly(ReasonCode.TELEMETRY_MISSING);
    }

    @Test void aMissingClientProbeIsMissingTelemetry() {
        healthyProbes();
        var c = collector.collect(50_000, null, clock.instant());
        assertThat(c.features()).isEmpty();
        assertThat(c.issues()).contains(ReasonCode.TELEMETRY_MISSING);
    }

    @Test void threeMerchantFailuresInARowIsAHardOutage() {
        healthyProbes();
        for (int i = 2; i >= 0; i--) windows.merchant().record(clock.instant().minusMillis(i), 5_000, false);
        var c = collector.collect(50_000, CLIENT, clock.instant());
        assertThat(c.hardOutage()).isTrue();
        assertThat(c.outageReasons()).contains(ReasonCode.MERCHANT_OUTAGE);
        assertThat(collector.hardOutageNow(clock.instant())).isTrue();
    }

    @Test void providerStatsAreMissingWithFewerThanFiveRecentAttemptsNeverZeroPercent() {
        healthyProbes();
        var f = collector.collect(50_000, CLIENT, clock.instant()).features().orElseThrow();
        assertThat(f.providerMetricsMissing()).isTrue();
        assertThat(f.providerTimeoutRate5m()).isNull();
    }

    @Test void untrustedClientProbeValuesAreClamped() {
        var p = new ClientProbe(List.of(-5L, 999_999L, 10L, 10L, 10L, 10L, 10L, 10L, 10L, 10L, 10L, 10L), 99, 99);
        assertThat(p.samplesMs()).hasSize(10).allMatch(v -> v >= 0 && v <= 30_000);
        assertThat(p.attempts()).isEqualTo(10);
        assertThat(p.failures()).isEqualTo(10);
    }
}
