package com.payshield.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.RiskPrediction;
import com.payshield.riskmodel.RiskPredictor;
import com.payshield.riskmodel.RuleBasedRiskPredictor;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class BudgetedRiskPredictorTest {
    static final PaymentFeatures F = new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13);
    static RiskPredictor model(java.util.function.Function<PaymentFeatures, RiskPrediction> f) {
        return new RiskPredictor() {
            @Override public RiskPrediction predict(PaymentFeatures x) { return f.apply(x); }
            @Override public String version() { return "risk-lr-test"; }
        };
    }

    @Test void usesTheModelWhenItAnswersWithinBudget() {
        var p = new BudgetedRiskPredictor(Optional.of(model(x -> new RiskPrediction(42, 0.42, List.of(), "risk-lr-test"))), Duration.ofMillis(250));
        assertThat(p.predict(F).modelVersion()).isEqualTo("risk-lr-test");
        assertThat(p.modelLoaded()).isTrue();
    }

    @Test void noModelMeansTheLabelledRuleBaseline() {
        var p = new BudgetedRiskPredictor(Optional.empty(), Duration.ofMillis(250));
        assertThat(p.predict(F).modelVersion()).isEqualTo(RuleBasedRiskPredictor.VERSION);
        assertThat(p.modelLoaded()).isFalse();
    }

    @Test void aSlowModelFallsBackToRulesWithinTheBudget() {
        var p = new BudgetedRiskPredictor(Optional.of(model(x -> { sleep(2_000); return new RiskPrediction(1, 0.01, List.of(), "risk-lr-test"); })), Duration.ofMillis(100));
        long t = System.nanoTime();
        assertThat(p.predict(F).modelVersion()).isEqualTo(RuleBasedRiskPredictor.VERSION);
        assertThat(Duration.ofNanos(System.nanoTime() - t)).isLessThan(Duration.ofMillis(1_000));
    }

    @Test void aCrashingModelFallsBackToRules() {
        var p = new BudgetedRiskPredictor(Optional.of(model(x -> { throw new IllegalStateException("boom"); })), Duration.ofMillis(250));
        assertThat(p.predict(F).modelVersion()).isEqualTo(RuleBasedRiskPredictor.VERSION);
    }

    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
}
