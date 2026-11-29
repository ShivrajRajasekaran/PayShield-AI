package com.payshield.riskmodel;

import static com.payshield.riskmodel.ReasonCode.*;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RuleBasedRiskPredictorTest {
    final RuleBasedRiskPredictor rules = new RuleBasedRiskPredictor();

    @Test void healthyIsLowWithNoReasons() {
        var p = rules.predict(new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13));
        assertThat(p.riskIndex()).isLessThan(30);
        assertThat(p.reasons()).isEmpty();
        assertThat(p.modelVersion()).isEqualTo("rules-v1");
        assertThat(p.probability()).as("rules are a risk index, never a calibrated probability").isNaN();
    }

    @Test void degradedMerchantAndTimeoutsAreHighWithReasons() {
        var p = rules.predict(new PaymentFeatures(80, 0, 2_500, 0.0, 250.0, 0.12, 0.0, 2_000, 50_000, 13));
        assertThat(p.riskIndex()).isGreaterThanOrEqualTo(60);
        assertThat(p.reasons()).containsExactly(MERCHANT_RESPONSE_DEGRADED, RECENT_PROVIDER_TIMEOUTS);
    }

    @Test void missingProviderMetricsAddsAReasonButNoInventedScore() {
        var p = rules.predict(new PaymentFeatures(80, 0, 120, 0.0, null, null, null, 2_000, 50_000, 13));
        assertThat(p.reasons()).containsExactly(PROVIDER_METRICS_MISSING);
        assertThat(p.riskIndex()).isEqualTo(5);
    }

    @Test void indexIsCappedAt100() {
        var p = rules.predict(new PaymentFeatures(5_000, 0.9, 9_000, 0.9, 9_000.0, 0.9, 0.9, 2_000, 50_000, 13));
        assertThat(p.riskIndex()).isEqualTo(100);
    }

    @Test void everyReasonHasPlainLanguageCopy() {
        for (var r : ReasonCode.values()) assertThat(r.label).isNotBlank().doesNotContain("_");
    }
}
