package com.payshield.common.error;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.jspecify.annotations.Nullable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

/**
 * An unknown /api path (static-resource handler) or a wrong method / media type on a known one (raised during handler
 * lookup, no handler yet) never reaches {@link ApiExceptionHandler}, whose advice applies to @RestController beans only.
 * Without this, those requests get an empty sendError() or Boot's /error JSON instead of our ProblemDetail.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1) // after DefaultErrorAttributes (records the error), before MVC's resolver composite
class ApiFallbackExceptionResolver implements HandlerExceptionResolver {
    @Override
    public @Nullable ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response,
                                                   @Nullable Object handler, Exception ex) {
        if (handler instanceof HandlerMethod || !(ex instanceof ErrorResponse error) || !isApi(request)) return null;
        error.getHeaders().forEach((name, values) -> values.forEach(v -> response.addHeader(name, v))); // Allow, Accept
        try {
            Problems.write(response, Problems.forStatus(error.getStatusCode()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new ModelAndView();
    }

    /** Decoded, container-normalised path (as routing and security see it), never the raw URI: "/%61pi/..." is "/api/...". */
    private static boolean isApi(HttpServletRequest request) {
        var pathInfo = request.getPathInfo();
        return (request.getServletPath() + (pathInfo == null ? "" : pathInfo)).startsWith("/api/");
    }
}
