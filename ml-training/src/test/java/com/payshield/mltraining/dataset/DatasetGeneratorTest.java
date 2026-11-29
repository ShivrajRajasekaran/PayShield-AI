package com.payshield.mltraining.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class DatasetGeneratorTest {
    static final DatasetGenerator.Config CFG = DatasetGenerator.Config.defaults(42).withHorizon(Duration.ofDays(3));
    static List<Example> data;

    @BeforeAll static void generate() { data = new DatasetGenerator().generate(CFG); }

    @Test void deterministicForASeedAndDifferentForAnother() {
        assertThat(new DatasetGenerator().generate(CFG)).isEqualTo(data);
        assertThat(new DatasetGenerator().generate(DatasetGenerator.Config.defaults(43).withHorizon(Duration.ofDays(3)))).isNotEqualTo(data);
    }

    @Test void timeOrderedRealisticVolumeAndPrevalence() {
        assertThat(data).isSortedAccordingTo(Comparator.comparing(Example::initiatedAt));
        assertThat(data).hasSizeBetween(11_000, 15_000);                        // Poisson, mean gap 20 s, over 3 days
        double prevalence = data.stream().filter(Example::delayed).count() / (double) data.size();
        assertThat(prevalence).isBetween(0.03, 0.35);
    }

    @Test void containsBothEdgeCasesFromSpec() {
        assertThat(data).anyMatch(e -> !e.degraded() && e.delayed());          // healthy conditions, unexpected failure
        assertThat(data).anyMatch(e -> e.degraded() && !e.delayed());          // unstable conditions, payment still fine
    }

    @Test void degradedConditionsRaiseTheDelayRate() {
        double degraded = rate(data.stream().filter(Example::degraded).toList()), healthy = rate(data.stream().filter(e -> !e.degraded()).toList());
        assertThat(degraded).isGreaterThan(2 * healthy);
    }

    @Test void providerMetricsAreSometimesMissingAndThenAllNull() {
        assertThat(data).anyMatch(e -> e.features().providerMetricsMissing()).anyMatch(e -> !e.features().providerMetricsMissing());
        assertThat(data).filteredOn(e -> e.features().providerMetricsMissing()).allSatisfy(e -> {
            assertThat(e.features().providerLatencyP95Ms()).isNull();
            assertThat(e.features().providerTimeoutRate5m()).isNull();
            assertThat(e.features().providerConfirmationDelayRate15m()).isNull();
        });
    }

    @Test void featuresAreWithinPhysicalRanges() {
        assertThat(data).allSatisfy(e -> {
            var f = e.features();
            assertThat(f.clientRequestErrorRate()).isBetween(0.0, 1.0);
            assertThat(f.merchantErrorRate5m()).isBetween(0.0, 1.0);
            assertThat(f.hourOfDay()).isBetween(0, 23);
            assertThat(f.telemetryAgeMs()).isBetween(0L, 5_000L);              // probes every 5 s
            assertThat(f.amountPaise()).isPositive();
        });
    }

    static double rate(List<Example> xs) { return xs.stream().filter(Example::delayed).count() / (double) xs.size(); }
}
