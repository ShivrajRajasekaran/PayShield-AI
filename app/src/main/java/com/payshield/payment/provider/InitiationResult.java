package com.payshield.payment.provider;

import com.payshield.payment.state.ProviderStatus;

/** Initiation outcomes are deliberately three-valued: a timeout is NOT a failure. Reasons are {@link ProviderReason} names. */
public sealed interface InitiationResult {
    record Accepted(String providerReference, ProviderStatus status) implements InitiationResult {}
    /** Provider definitively refused (400/422 validation, reason HTTP_4XX). Nothing was charged. */
    record Rejected(String reason) implements InitiationResult {}
    /** Timeout, IO error, 5xx, 409, auth failure, unreadable or non-echoing 2xx: the provider MAY have accepted. Verify by lookup. */
    record Indeterminate(String reason) implements InitiationResult {}
}
