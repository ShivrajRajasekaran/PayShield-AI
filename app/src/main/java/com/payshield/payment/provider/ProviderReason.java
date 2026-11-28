package com.payshield.payment.provider;

/**
 * The only values a {@link InitiationResult.Rejected}, {@link InitiationResult.Indeterminate} or
 * {@link LookupResult.Unavailable} reason may carry (as {@code name()}). Callers persist them in the audit log, so they are
 * stable codes, never free text; the HTTP status and exception classes go to the application log only.
 */
public enum ProviderReason {
    /** 4xx other than 401/403/409: 400/422 on initiation is a Rejected; elsewhere (404 on create, 429, ...) it is not evidence. */
    HTTP_4XX,
    /** Idempotency-key reuse or merchant reference already in use: the provider may hold a payment for it. */
    HTTP_409,
    HTTP_5XX,
    /** 401/403: our API key was refused (misconfiguration). */
    AUTH_REJECTED,
    /** 1xx/3xx or a 2xx other than the expected ones. Redirects are never followed. */
    UNEXPECTED_STATUS,
    /** Connect or total read deadline exceeded. */
    TIMEOUT,
    /** Connection refused/reset, truncated or garbled response. */
    IO,
    /** Body empty, not JSON, or rejected by the strict JSON rules (e.g. "50000" or 500.5 for an integer amount). */
    UNREADABLE_BODY,
    /** A required field is absent, null or blank. */
    MISSING_FIELD,
    /** The provider described a different payment (merchantReference, amountPaise or currency differ from ours). */
    ECHO_MISMATCH,
    /** Recovery evidence we do not recognise (e.g. a new CHARGEBACK): never read it as NONE. */
    UNKNOWN_RECOVERY,
    /** An initiation answer (e.g. an idempotent replay) already reports recovery evidence: resolve it by lookup, never credit from it. */
    RECOVERY_ON_INITIATION,
    /** Anything else thrown while calling the provider; treated as "may have happened". */
    UNEXPECTED_ERROR
}
