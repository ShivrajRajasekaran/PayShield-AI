package com.payshield.riskmodel;

import java.util.List;

/** Raw {@link PaymentFeatures} → the model's numeric vector. Shared verbatim by training and serving. */
public final class FeatureEncoder {
    /** FROZEN. Changing order or meaning requires a new model version; artifact loading refuses a mismatch. */
    public static final List<String> FEATURE_ORDER = List.of(
        "client_rtt_p95_log", "client_request_error_rate", "merchant_latency_p95_log", "merchant_error_rate_5m",
        "provider_latency_p95_log", "provider_timeout_rate_5m", "provider_confirmation_delay_rate_15m", "provider_metrics_missing",
        "telemetry_age_s", "amount_log", "hour_sin", "hour_cos");

    /** Training-set medians used when provider metrics are unavailable — always paired with the missing flag. */
    public record Imputation(double providerLatencyP95Ms, double providerTimeoutRate5m, double providerConfirmationDelayRate15m) {}

    private FeatureEncoder() {}

    public static double[] encode(PaymentFeatures f, Imputation imp) {
        double angle = 2 * Math.PI * f.hourOfDay() / 24.0;
        return new double[]{
            Math.log1p(f.clientRttP95Ms()), f.clientRequestErrorRate(),
            Math.log1p(f.merchantLatencyP95Ms()), f.merchantErrorRate5m(),
            Math.log1p(orElse(f.providerLatencyP95Ms(), imp.providerLatencyP95Ms())),
            orElse(f.providerTimeoutRate5m(), imp.providerTimeoutRate5m()),
            orElse(f.providerConfirmationDelayRate15m(), imp.providerConfirmationDelayRate15m()),
            f.providerMetricsMissing() ? 1.0 : 0.0,
            f.telemetryAgeMs() / 1000.0, Math.log1p(f.amountPaise() / 100.0), Math.sin(angle), Math.cos(angle)};
    }

    private static double orElse(Double v, double fallback) { return v == null ? fallback : v; }
}
