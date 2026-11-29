package com.payshield.riskmodel;

/**
 * Pre-payment features (spec §11), all observable BEFORE initiation. The label ({@code confirmation_delayed}) is never part
 * of this record. Provider metrics are nullable: "unavailable" must never read as "healthy".
 */
public record PaymentFeatures(double clientRttP95Ms, double clientRequestErrorRate, double merchantLatencyP95Ms, double merchantErrorRate5m,
                              Double providerLatencyP95Ms, Double providerTimeoutRate5m, Double providerConfirmationDelayRate15m,
                              long telemetryAgeMs, long amountPaise, int hourOfDay) {
    public boolean providerMetricsMissing() {
        return providerLatencyP95Ms == null || providerTimeoutRate5m == null || providerConfirmationDelayRate15m == null;
    }
}
