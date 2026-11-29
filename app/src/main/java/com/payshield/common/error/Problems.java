package com.payshield.common.error;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.server.ServletServerHttpResponse;

/** The single ProblemDetail shape (RFC 9457) for every API error, whether raised in MVC or in the security filter chain. */
public final class Problems {
    private Problems() {}
    /** Default constructor registers Spring's ProblemDetail mixin (flattens `properties` such as `code`). */
    private static final JacksonJsonHttpMessageConverter JSON = new JacksonJsonHttpMessageConverter();

    public static ProblemDetail of(ErrorCode code, String detail) {
        var pd = ProblemDetail.forStatusAndDetail(code.status, detail);
        pd.setType(URI.create("urn:payshield:problem:" + code.name()));
        pd.setTitle(code.title);
        pd.setProperty("code", code.name());
        return pd;
    }

    /** Framework errors (bad params, unknown path, wrong method...) get a fixed detail so no exception text reaches clients. */
    public static ProblemDetail forStatus(HttpStatusCode status) {
        return switch (status.value()) {
            case 403 -> of(ErrorCode.FORBIDDEN, "You do not have access to this resource.");
            case 404 -> of(ErrorCode.NOT_FOUND, "Resource not found.");
            case 405 -> of(ErrorCode.METHOD_NOT_ALLOWED, "This method is not supported for this resource.");
            case 406 -> of(ErrorCode.NOT_ACCEPTABLE, "No acceptable representation is available.");
            case 415 -> of(ErrorCode.UNSUPPORTED_MEDIA_TYPE, "This content type is not supported.");
            case 503 -> of(ErrorCode.SERVICE_UNAVAILABLE, "The service is briefly unavailable. Please try again in a few seconds.");
            // Other unmapped statuses deliberately collapse to a coherent code (413 -> 400) until one is actually needed.
            default -> status.is4xxClientError() ? of(ErrorCode.VALIDATION_FAILED, "Request validation failed.")
                                                 : of(ErrorCode.INTERNAL, "Something went wrong. Please try again.");
        };
    }

    /** For code outside MVC return-value handling (security handlers, exception resolvers). */
    public static void write(HttpServletResponse response, ProblemDetail problem) throws IOException {
        response.setStatus(problem.getStatus());
        JSON.write(problem, MediaType.APPLICATION_PROBLEM_JSON, new ServletServerHttpResponse(response));
    }
}
