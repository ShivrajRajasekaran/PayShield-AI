package com.payshield.riskmodel;

import java.util.List;

/** riskIndex 0..100. {@code probability} is calibrated only for model versions whose manifest says so; otherwise NaN. */
public record RiskPrediction(int riskIndex, double probability, List<ReasonCode> reasons, String modelVersion) {
    public RiskPrediction { reasons = List.copyOf(reasons); }
}
