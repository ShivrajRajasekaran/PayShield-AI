package com.payshield.risk;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.riskmodel.ReasonCode;
import com.payshield.riskmodel.RiskPrediction;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Function;

/**
 * Turns collected features into a D3 decision. Order matters: a hard outage blocks before anything is scored; missing or
 * stale telemetry is UNKNOWN with NO score (never a made-up low one); only then is the predictor asked.
 */
public final class RiskPolicy {
    public record Decision(Integer riskIndex, RiskLevel level, boolean hardOutage, List<ReasonCode> reasons, String modelVersion,
                           boolean telemetryComplete, Gate gate) {}
    public static final String NO_MODEL = "none";
    private final RiskProperties props;

    public RiskPolicy(RiskProperties props) { this.props = props; }

    public Decision decide(CollectedFeatures c, Function<PaymentFeatures, RiskPrediction> predictor) {
        if (c.hardOutage()) return new Decision(null, RiskLevel.HIGH, true, c.outageReasons(), NO_MODEL, false, Gate.BLOCKED);
        if (c.features().isEmpty()) return new Decision(null, RiskLevel.UNKNOWN, false, c.issues(), NO_MODEL, false, Gate.ACKNOWLEDGE_TO_CONTINUE);
        var f = c.features().get();
        var p = predictor.apply(f);
        int index = p.riskIndex();
        var level = band(index);
        if (f.providerMetricsMissing() && level == RiskLevel.LOW) { level = RiskLevel.MEDIUM; index = Math.max(index, props.bands().mediumFrom()); }
        var reasons = new LinkedHashSet<>(p.reasons());
        if (f.providerMetricsMissing()) reasons.add(ReasonCode.PROVIDER_METRICS_MISSING);
        return new Decision(index, level, false, List.copyOf(reasons), p.modelVersion(), !f.providerMetricsMissing(), Gate.of(level, false));
    }

    RiskLevel band(int index) {
        return index >= props.bands().highFrom() ? RiskLevel.HIGH : index >= props.bands().mediumFrom() ? RiskLevel.MEDIUM : RiskLevel.LOW;
    }
}
