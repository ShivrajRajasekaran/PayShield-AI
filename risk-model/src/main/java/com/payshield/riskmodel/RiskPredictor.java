package com.payshield.riskmodel;

/** Implementations must be thread-safe and side-effect free. */
public interface RiskPredictor {
    RiskPrediction predict(PaymentFeatures features);
    String version();
}
