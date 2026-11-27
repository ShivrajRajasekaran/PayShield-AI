package com.payshield.common.error;

import org.springframework.http.HttpStatus;

/** API problem catalogue: each code is the {@code code} property and the suffix of {@code urn:payshield:problem:<CODE>}. */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST), IDEMPOTENCY_KEY_MISSING(HttpStatus.BAD_REQUEST),
    CSRF_INVALID(HttpStatus.FORBIDDEN), FORBIDDEN(HttpStatus.FORBIDDEN),
    NOT_FOUND(HttpStatus.NOT_FOUND), METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE), UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    AMOUNT_OUT_OF_RANGE(HttpStatus.UNPROCESSABLE_ENTITY),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT), INTENT_NOT_PAYABLE(HttpStatus.CONFLICT),
    RISK_ASSESSMENT_REQUIRED(HttpStatus.CONFLICT), RISK_ASSESSMENT_EXPIRED(HttpStatus.CONFLICT),
    ACKNOWLEDGEMENT_REQUIRED(HttpStatus.CONFLICT), HARD_OUTAGE(HttpStatus.CONFLICT),
    RECHECK_TOO_SOON(HttpStatus.TOO_MANY_REQUESTS), STATUS_CHECK_TOO_SOON(HttpStatus.TOO_MANY_REQUESTS),
    INTERNAL(HttpStatus.INTERNAL_SERVER_ERROR);

    public final HttpStatus status;
    ErrorCode(HttpStatus status) { this.status = status; }
}
