package com.payshield.riskmodel;

import static com.payshield.riskmodel.ReasonCode.*;

import java.util.ArrayList;

/**
 * Transparent baseline (spec §11 step 1) and the serving fallback. Its thresholds are the same ones Screen 2 uses for its
 * signal labels, so a signal and a reason never disagree.
 */
public final class RuleBasedRiskPredictor implements RiskPredictor {
    public static final String VERSION = "rules-v1";
    public static final double MERCHANT_SLOW_MS = 800, MERCHANT_VERY_SLOW_MS = 2_000, MERCHANT_ERROR_RATE = 0.05;
    public static final double PROVIDER_SLOW_MS = 1_500, PROVIDER_TIMEOUT_RATE = 0.05, CONFIRMATION_DELAY_RATE = 0.10;
    public static final double CLIENT_SLOW_MS = 1_500, CLIENT_ERROR_RATE = 0.20;

    @Override public String version() { return VERSION; }

    @Override
    public RiskPrediction predict(PaymentFeatures f) {
        int score = 5;
        var reasons = new ArrayList<ReasonCode>();
        if (f.merchantLatencyP95Ms() > MERCHANT_SLOW_MS) { score += f.merchantLatencyP95Ms() > MERCHANT_VERY_SLOW_MS ? 45 : 30; reasons.add(MERCHANT_RESPONSE_DEGRADED); }
        if (f.merchantErrorRate5m() >= MERCHANT_ERROR_RATE) { score += 25; reasons.add(MERCHANT_ERRORS_ELEVATED); }
        if (f.providerTimeoutRate5m() != null && f.providerTimeoutRate5m() >= PROVIDER_TIMEOUT_RATE) { score += 35; reasons.add(RECENT_PROVIDER_TIMEOUTS); }
        if (f.providerLatencyP95Ms() != null && f.providerLatencyP95Ms() > PROVIDER_SLOW_MS) { score += 20; reasons.add(PROVIDER_RESPONSE_SLOW); }
        if (f.providerConfirmationDelayRate15m() != null && f.providerConfirmationDelayRate15m() >= CONFIRMATION_DELAY_RATE) { score += 30; reasons.add(CONFIRMATION_DELAYS_ELEVATED); }
        if (f.clientRttP95Ms() > CLIENT_SLOW_MS || f.clientRequestErrorRate() >= CLIENT_ERROR_RATE) { score += 20; reasons.add(CLIENT_CONNECTION_UNSTABLE); }
        if (f.providerMetricsMissing()) reasons.add(PROVIDER_METRICS_MISSING);
        return new RiskPrediction(Math.min(100, score), Double.NaN, reasons, VERSION);
    }
}
