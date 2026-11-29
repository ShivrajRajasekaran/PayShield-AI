package com.payshield.common.error;

import java.time.Duration;

/** A domain failure the API reports as a ProblemDetail; the message is the client-facing {@code detail}. */
public class PayShieldException extends RuntimeException {
    private final ErrorCode code; private final Duration retryAfter;
    public PayShieldException(ErrorCode code, String detail) { this(code, detail, null); }
    public PayShieldException(ErrorCode code, String detail, Duration retryAfter) { super(detail); this.code = code; this.retryAfter = retryAfter; }
    public ErrorCode code() { return code; }
    public Duration retryAfter() { return retryAfter; }
    public static PayShieldException notFound() { return new PayShieldException(ErrorCode.NOT_FOUND, "Resource not found."); }
}
