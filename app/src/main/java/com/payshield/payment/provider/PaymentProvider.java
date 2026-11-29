package com.payshield.payment.provider;

/**
 * Outbound payment provider port. Implementations are pure HTTP and never throw for provider/network failures: every
 * failure is folded into an honest result. Invalid caller input (null fields, malformed idempotency key) is a programming
 * error and throws before anything is sent.
 *
 * <p>Callers must NOT invoke {@link #initiate} or {@link #lookup} inside a DB transaction or while holding row locks (no
 * locks across network calls). Implementations reject a call made inside an active transaction on the calling thread, but
 * that guard is defence in depth only: it cannot see a transaction suspended by {@code NOT_SUPPORTED}, or locks held by
 * another thread waiting on this call. The probes are exempt from the guard: they carry no money meaning and are called by
 * schedulers.
 */
public interface PaymentProvider {
    String name();
    InitiationResult initiate(ProviderPaymentRequest request, String idempotencyKey);
    LookupResult lookup(String merchantReference);
    /**
     * Lookup that may use the provider's own reference recorded at initiation ({@code null} when none was recorded), e.g. a
     * Razorpay order id. Providers that look up by merchant reference alone keep the default.
     */
    default LookupResult lookup(String merchantReference, String providerReference) { return lookup(merchantReference); }
    /** Provider status feed for health probes: ok when reachable and reporting UP. */
    ProbeResult probeHealth();
    ProbeResult probeMerchant();
    record ProbeResult(boolean ok, long latencyMs) {}
}
