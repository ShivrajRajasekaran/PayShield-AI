package com.payshield.common.error;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * REST controllers only (HTML pages get PageExceptionAdvice, Task 1.12). Highest precedence wins for @RestController.
 * Spring MVC's own exceptions (type mismatch, unreadable body, validation...) keep their status via the base class and
 * are re-shaped in {@link #createResponseEntity}; errors raised before a controller is chosen go through
 * {@link ApiFallbackExceptionResolver}. Security exceptions are raised in the filter chain and never reach this advice.
 */
@RestControllerAdvice(annotations = RestController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(PayShieldException.class)
    ResponseEntity<ProblemDetail> handle(PayShieldException e) {
        var builder = ResponseEntity.status(e.code().status);
        // Round up: a truncated Retry-After sends the client back too early, into another 429.
        if (e.retryAfter() != null) builder.header(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, Math.ceilDiv(e.retryAfter().toMillis(), 1000))));
        return builder.body(Problems.of(e.code(), e.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> handle(Exception e) {
        if (DatabaseUnavailable.causedBy(e)) {
            // expected on a serverless database (cold start, dropped idle connection): retryable, and the provider re-delivers
            // a webhook that got this 503. Class names only: driver messages can quote hosts and ports.
            log.warn("database unavailable, answering 503 cause={}", CauseChain.of(e));
            return ResponseEntity.status(ErrorCode.SERVICE_UNAVAILABLE.status).header(HttpHeaders.RETRY_AFTER, "5")
                .body(Problems.of(ErrorCode.SERVICE_UNAVAILABLE, "The service is briefly unavailable. Please try again in a few seconds."));
        }
        log.error("Unhandled exception type={}", e.getClass().getName(), e);
        return ResponseEntity.internalServerError().body(Problems.of(ErrorCode.INTERNAL, "Something went wrong. Please try again."));
    }

    /** Framework 5xx (e.g. HttpMessageNotWritableException) would otherwise be an unlogged 500; 4xx stay quiet. */
    @Override
    protected @Nullable ResponseEntity<Object> handleExceptionInternal(Exception ex, @Nullable Object body, HttpHeaders headers,
                                                                       HttpStatusCode status, WebRequest request) {
        if (status.is5xxServerError()) log.error("Framework exception type={}", ex.getClass().getName(), ex);
        return super.handleExceptionInternal(ex, body, headers, status, request);
    }

    @Override
    protected ResponseEntity<Object> createResponseEntity(@Nullable Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        var problem = Problems.forStatus(status);
        return ResponseEntity.status(problem.getStatus()).headers(headers).body(problem);
    }
}
