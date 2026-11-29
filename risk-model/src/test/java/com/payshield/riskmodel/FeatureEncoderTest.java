package com.payshield.riskmodel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class FeatureEncoderTest {
    static final FeatureEncoder.Imputation IMP = new FeatureEncoder.Imputation(300, 0.01, 0.02);
    static PaymentFeatures healthy() { return new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13); }

    @Test void orderIsFrozenAndLabelFree() {
        assertThat(FeatureEncoder.FEATURE_ORDER).hasSize(12).doesNotContain("confirmation_delayed").doesNotHaveDuplicates();
    }

    @Test void encodesInOrder() {
        double[] v = FeatureEncoder.encode(healthy(), IMP);
        assertThat(v).hasSize(12);
        assertThat(v[0]).isCloseTo(Math.log1p(80), within(1e-9));
        assertThat(v[7]).isZero();                                   // provider_metrics_missing
        assertThat(v[8]).isCloseTo(2.0, within(1e-9));              // telemetry_age_s
        assertThat(v[10]).isCloseTo(Math.sin(2 * Math.PI * 13 / 24), within(1e-9));
    }

    @Test void missingProviderMetricsAreImputedAndFlaggedNeverZeroRisk() {
        var f = new PaymentFeatures(80, 0, 120, 0.0, null, null, null, 2_000, 50_000, 13);
        double[] v = FeatureEncoder.encode(f, IMP);
        assertThat(f.providerMetricsMissing()).isTrue();
        assertThat(v[4]).isCloseTo(Math.log1p(300), within(1e-9));
        assertThat(v[5]).isEqualTo(0.01);
        assertThat(v[6]).isEqualTo(0.02);
        assertThat(v[7]).isEqualTo(1.0);
    }
}
