package com.payshield.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.RiskPrediction;
import com.payshield.riskmodel.RiskPredictor;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RiskModelWarmUpTest {
    @Test void warmUpExercisesTheScoringPathBeforeTheFirstVisitor() {
        var calls = new AtomicInteger();
        RiskModelConfig.warmUp(new RiskPredictor() {
            @Override public String version() { return "m"; }
            @Override public RiskPrediction predict(PaymentFeatures f) { calls.incrementAndGet(); return new RiskPrediction(5, 0.05, List.of(), "m"); }
        });
        assertThat(calls).hasValue(RiskModelConfig.WARM_UP_PREDICTIONS);
    }

    @Test void aFailingWarmUpNeverBreaksStartup() {
        assertThatCode(() -> RiskModelConfig.warmUp(new RiskPredictor() {
            @Override public String version() { return "m"; }
            @Override public RiskPrediction predict(PaymentFeatures f) { throw new IllegalStateException("boom"); }
        })).doesNotThrowAnyException();
    }
}
