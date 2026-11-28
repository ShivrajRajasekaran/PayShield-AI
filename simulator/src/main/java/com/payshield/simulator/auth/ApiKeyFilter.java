package com.payshield.simulator.auth;

import com.payshield.simulator.config.SimProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Bearer API key on every /sim/v1/** route (D4). /actuator/health stays open for the compose healthcheck. */
@Component
class ApiKeyFilter extends OncePerRequestFilter {
    private final byte[] expectedDigest;
    ApiKeyFilter(SimProperties props) { this.expectedDigest = sha256("Bearer " + props.apiKey()); }

    /** Servlet path is the container-decoded, normalised path: "/%73im/v1/health" must not slip past a raw-URI prefix check. */
    @Override protected boolean shouldNotFilter(HttpServletRequest req) {
        String path = req.getServletPath() + Objects.toString(req.getPathInfo(), "");
        return !(path.equals("/sim/v1") || path.startsWith("/sim/v1/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String header = req.getHeader(HttpHeaders.AUTHORIZATION);
        // digest both sides so the constant-time compare does not leak the key length
        if (header == null || !MessageDigest.isEqual(expectedDigest, sha256(header))) {
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            res.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
            res.getWriter().write("{\"error\":\"unauthorized\"}");
            return;
        }
        chain.doFilter(req, res);
    }

    private static byte[] sha256(String s) {
        try { return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
