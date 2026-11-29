package com.payshield.simulator.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Keeps the app's {@code X-Correlation-Id} (sent on every provider call) so both services' logs of one payment line up.
 * Same rules as the app's filter: a malformed id is replaced, never logged. A separate deployable, hence its own copy.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CorrelationIdFilter extends OncePerRequestFilter {
    static final String HEADER = "X-Correlation-Id", MDC_KEY = "correlationId";
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9-]{8,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String incoming = req.getHeader(HEADER);
        String cid = incoming != null && VALID.matcher(incoming).matches() ? incoming : UUID.randomUUID().toString();
        res.setHeader(HEADER, cid);
        MDC.put(MDC_KEY, cid);
        try { chain.doFilter(req, res); } finally { MDC.remove(MDC_KEY); }
    }
}
