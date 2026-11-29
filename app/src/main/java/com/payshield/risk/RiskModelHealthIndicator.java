package com.payshield.risk;

import com.payshield.riskmodel.RuleBasedRiskPredictor;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/** Visible in /actuator/health (details for admins only): the model's state, without failing the app when it fell back. */
@Component("riskModel")
class RiskModelHealthIndicator implements HealthIndicator {
    private final BudgetedRiskPredictor predictor;
    RiskModelHealthIndicator(BudgetedRiskPredictor predictor) { this.predictor = predictor; }

    @Override public Health health() {
        return predictor.modelLoaded() ? Health.up().withDetail("model", predictor.version()).build()
                                       : Health.status("DEGRADED").withDetail("fallback", RuleBasedRiskPredictor.VERSION).build();
    }
}
