package com.payshield.payment.provider;

/**
 * Outbound payment provider port. Implementations are pure HTTP and never throw for provider/network failures: every
 * failure is folded into an honest result. Callers must NOT invoke them inside a DB transaction or while holding row
 * locks (no locks across network calls).
 */
public interface PaymentProvider {
    String name();
    InitiationResult initiate(ProviderPaymentRequest request, String idempotencyKey);
    LookupResult lookup(String merchantReference);
    /** Provider status feed for health probes: ok when reachable and reporting UP. */
    ProbeResult probeHealth();
    ProbeResult probeMerchant();
    record ProbeResult(boolean ok, long latencyMs) {}
}
