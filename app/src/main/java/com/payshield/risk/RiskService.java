package com.payshield.risk;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.common.web.Cooldowns;
import com.payshield.payment.TopupIntentRepository;
import com.payshield.risk.telemetry.ClientProbe;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** Assess → persist → audit. No transaction is held while the model runs; each insert is its own statement. */
@Service
public class RiskService {
    public record Assessed(RiskAssessment assessment, List<RiskSignals.Signal> signals) {}

    private final TopupIntentRepository intents; private final HealthFeatureCollector collector; private final RiskPolicy policy;
    private final BudgetedRiskPredictor predictor; private final RiskAssessmentRepository repo; private final RiskProperties props;
    private final AuditLog audit; private final JsonMapper json; private final Clock clock; private final Cooldowns rechecks;
    private final io.micrometer.core.instrument.MeterRegistry meters;

    RiskService(TopupIntentRepository intents, HealthFeatureCollector collector, RiskPolicy policy, BudgetedRiskPredictor predictor,
                RiskAssessmentRepository repo, RiskProperties props, AuditLog audit, JsonMapper json, Clock clock,
                io.micrometer.core.instrument.MeterRegistry meters) {
        this.intents = intents; this.collector = collector; this.policy = policy; this.predictor = predictor; this.repo = repo;
        this.props = props; this.audit = audit; this.json = json; this.clock = clock; this.meters = meters;
        this.rechecks = new Cooldowns(props.recheckCooldown(), ErrorCode.RECHECK_TOO_SOON);
    }

    /**
     * @throws PayShieldException NOT_FOUND (unknown or foreign intent, checked first), INTENT_NOT_PAYABLE, RECHECK_TOO_SOON
     */
    public Assessed assess(UUID customerId, UUID intentId, ClientProbe client) {
        var intent = intents.findByIdAndCustomerId(intentId, customerId).orElseThrow(PayShieldException::notFound);
        var now = clock.instant();
        if (!intent.isPayable(now)) throw new PayShieldException(ErrorCode.INTENT_NOT_PAYABLE, "This top-up can no longer be paid.");
        rechecks.acquire(intentId, now);
        var collected = collector.collect(intent.getAmountPaise(), client, now);
        var d = policy.decide(collected, this::timedPredict);
        var a = new RiskAssessment(UUID.randomUUID(), intentId, d.riskIndex(), d.level(), d.hardOutage(), d.reasons(), d.modelVersion(),
                                   d.telemetryComplete(), now, now.plus(props.assessmentTtl()), null);
        repo.insert(a, json.writeValueAsString(collected.raw()));
        audit.record("topup_intent", intentId, Actor.customer(customerId), "RISK_ASSESSED",
                     Map.of("level", a.level().name(), "model", a.modelVersion(), "hardOutage", a.hardOutage()));
        meters.counter("payshield.risk.assessments", "level", a.level().name(), "model", a.modelVersion(), "hardOutage", String.valueOf(a.hardOutage()))
            .increment();
        return new Assessed(a, RiskSignals.of(collected));
    }

    /** {@code payshield.risk.inference{model}}: wall time of one prediction, including the budget fallback to rules-v1. */
    private com.payshield.riskmodel.RiskPrediction timedPredict(com.payshield.riskmodel.PaymentFeatures f) {
        var sample = io.micrometer.core.instrument.Timer.start(meters);
        var prediction = predictor.predict(f);
        sample.stop(meters.timer("payshield.risk.inference", "model", prediction.modelVersion()));
        return prediction;
    }

    public Optional<RiskAssessment> latest(UUID intentId) { return repo.latest(intentId); }

    public boolean acknowledge(UUID assessmentId) { return repo.acknowledge(assessmentId, clock.instant()); }

    /** Pay-time revalidation of hard availability: probe windows only, no model, no I/O. */
    public boolean hardOutageNow() { return collector.hardOutageNow(clock.instant()); }
}
