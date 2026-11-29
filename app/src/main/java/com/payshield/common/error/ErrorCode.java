package com.payshield.common.error;

import org.springframework.http.HttpStatus;

/**
 * API problem catalogue: each code is the {@code code} property and the suffix of {@code urn:payshield:problem:<CODE>};
 * {@code title} is the RFC 9457 human-readable summary of the problem type.
 */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Validation failed"),
    IDEMPOTENCY_KEY_MISSING(HttpStatus.BAD_REQUEST, "Idempotency key missing"),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "Authentication required"),
    CSRF_INVALID(HttpStatus.FORBIDDEN, "CSRF token invalid"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "Forbidden"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Not found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed"),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE, "Not acceptable"),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type"),
    AMOUNT_OUT_OF_RANGE(HttpStatus.UNPROCESSABLE_ENTITY, "Amount out of range"),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT, "Idempotency key reused"),
    INTENT_NOT_PAYABLE(HttpStatus.CONFLICT, "Top-up cannot be paid"),
    RISK_ASSESSMENT_REQUIRED(HttpStatus.CONFLICT, "Risk assessment required"),
    RISK_ASSESSMENT_EXPIRED(HttpStatus.CONFLICT, "Risk assessment expired"),
    ACKNOWLEDGEMENT_REQUIRED(HttpStatus.CONFLICT, "Acknowledgement required"),
    HARD_OUTAGE(HttpStatus.CONFLICT, "Payments temporarily unavailable"),
    CASE_RESOLVED(HttpStatus.CONFLICT, "Case already resolved"),
    RECHECK_TOO_SOON(HttpStatus.TOO_MANY_REQUESTS, "Recheck too soon"),
    STATUS_CHECK_TOO_SOON(HttpStatus.TOO_MANY_REQUESTS, "Status check too soon"),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Too many requests"),
    CHECKOUT_INVALID(HttpStatus.BAD_REQUEST, "Checkout result invalid"),
    INTERNAL(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error"),
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Service temporarily unavailable");

    public final HttpStatus status;
    public final String title;
    ErrorCode(HttpStatus status, String title) { this.status = status; this.title = title; }
}
