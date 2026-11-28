package com.payshield.riskmodel;

/** Plain-language reasons shown to customers. {@link #label} is the ONLY customer-facing copy for a reason. */
public enum ReasonCode {
    MERCHANT_RESPONSE_DEGRADED("Merchant service is responding slowly"),
    MERCHANT_ERRORS_ELEVATED("Merchant service errors are elevated"),
    RECENT_PROVIDER_TIMEOUTS("Recent payment-provider timeouts"),
    PROVIDER_RESPONSE_SLOW("Payment provider is responding slowly"),
    CONFIRMATION_DELAYS_ELEVATED("Recent confirmations are taking longer than usual"),
    CLIENT_CONNECTION_UNSTABLE("Your connection looks unstable"),
    PROVIDER_METRICS_MISSING("Payment-provider health is unavailable, so we can't vouch for it"),
    TELEMETRY_STALE("Health data is out of date"),
    TELEMETRY_MISSING("Not enough health data yet"),
    MERCHANT_OUTAGE("Merchant service is currently unavailable"),
    PROVIDER_UNREACHABLE("Payment provider is unreachable");

    public final String label;
    ReasonCode(String label) { this.label = label; }
}
