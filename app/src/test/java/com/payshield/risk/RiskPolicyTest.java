package com.payshield.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.ReasonCode;
import com.payshield.riskmodel.RiskPrediction;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** D3 graduated consent with the Week-2 bands re-tuned on validation: LOW < 10 ≤ MEDIUM < 30 ≤ HIGH. */
class RiskPolicyTest {
    final RiskPolicy policy = new RiskPolicy(new RiskProperties(null, null, null, null, null, null, null, null));
    static final PaymentFeatures F = new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13);
    static final PaymentFeatures F_NO_PROVIDER = new PaymentFeatures(80, 0, 120, 0.0, null, null, null, 2_000, 50_000, 13);
    static CollectedFeatures ok(PaymentFeatures f) { return new CollectedFeatures(Optional.of(f), List.of(), false, List.of(), Map.of()); }
    static RiskPrediction pred(int idx) { return new RiskPrediction(idx, idx / 100.0, List.of(), "risk-lr-v1"); }

    @Test void bandsAndGates() {
        assertThat(policy.decide(ok(F), f -> pred(9))).extracting(RiskPolicy.Decision::level, RiskPolicy.Decision::gate).containsExactly(RiskLevel.LOW, Gate.PAY);
        assertThat(policy.decide(ok(F), f -> pred(10))).extracting(RiskPolicy.Decision::level, RiskPolicy.Decision::gate).containsExactly(RiskLevel.MEDIUM, Gate.PAY_WITH_CAUTION);
        assertThat(policy.decide(ok(F), f -> pred(29))).extracting(RiskPolicy.Decision::level).isEqualTo(RiskLevel.MEDIUM);
        assertThat(policy.decide(ok(F), f -> pred(30))).extracting(RiskPolicy.Decision::level, RiskPolicy.Decision::gate).containsExactly(RiskLevel.HIGH, Gate.ACKNOWLEDGE_TO_CONTINUE);
    }

    @Test void missingProviderMetricsFloorAtMediumAndAreNeverReportedComplete() {
        var d = policy.decide(ok(F_NO_PROVIDER), f -> pred(2));
        assertThat(d.level()).isEqualTo(RiskLevel.MEDIUM);
        assertThat(d.riskIndex()).isEqualTo(10);
        assertThat(d.telemetryComplete()).isFalse();
        assertThat(d.reasons()).contains(ReasonCode.PROVIDER_METRICS_MISSING);
    }

    @Test void staleTelemetryIsUnknownWithoutAScoreAndTheModelIsNotAsked() {
        var d = policy.decide(new CollectedFeatures(Optional.empty(), List.of(ReasonCode.TELEMETRY_STALE), false, List.of(), Map.of()),
            f -> { throw new AssertionError("must not predict"); });
        assertThat(d.level()).isEqualTo(RiskLevel.UNKNOWN);
        assertThat(d.riskIndex()).isNull();
        assertThat(d.gate()).isEqualTo(Gate.ACKNOWLEDGE_TO_CONTINUE);
        assertThat(d.reasons()).containsExactly(ReasonCode.TELEMETRY_STALE);
    }

    @Test void aHardOutageBlocksWhateverTheModelSays() {
        var d = policy.decide(new CollectedFeatures(Optional.of(F), List.of(), true, List.of(ReasonCode.MERCHANT_OUTAGE), Map.of()), f -> pred(1));
        assertThat(d.gate()).isEqualTo(Gate.BLOCKED);
        assertThat(d.hardOutage()).isTrue();
        assertThat(d.riskIndex()).isNull();
        assertThat(d.reasons()).containsExactly(ReasonCode.MERCHANT_OUTAGE);
    }
}
