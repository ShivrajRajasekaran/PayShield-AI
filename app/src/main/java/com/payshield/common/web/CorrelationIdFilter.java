package com.payshield.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * First filter in the chain (before Spring Security, so a 401/403 is correlated too). A well-formed incoming
 * {@code X-Correlation-Id} is kept so a caller can trace across services; anything else is replaced, never reflected.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String incoming = req.getHeader(CorrelationIds.HEADER);
        String cid = CorrelationIds.valid(incoming) ? incoming : UUID.randomUUID().toString();
        res.setHeader(CorrelationIds.HEADER, cid);
        try (var scope = CorrelationIds.put(cid)) {
            chain.doFilter(req, res);
        }
    }
}
