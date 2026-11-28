package com.payshield.payment.provider;

public sealed interface LookupResult {
    record Found(ProviderPaymentSnapshot snapshot) implements LookupResult {}
    record NotFound() implements LookupResult {}
    /**
     * No trustworthy answer (timeout, IO, non-200/404, unreadable, incomplete or unrecognised body): the payment state is
     * unchanged. The reason is a {@link ProviderReason} name.
     */
    record Unavailable(String reason) implements LookupResult {}
}
