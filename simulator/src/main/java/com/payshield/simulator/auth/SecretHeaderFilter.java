package com.payshield.simulator.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/** Requires one header to equal a secret on every route under a path prefix; 401 otherwise. */
abstract class SecretHeaderFilter extends OncePerRequestFilter {
    private final String prefix, header;
    private final byte[] expectedDigest;

    SecretHeaderFilter(String prefix, String header, String expectedValue) {
        this.prefix = prefix; this.header = header; this.expectedDigest = sha256(expectedValue);
    }

    /** Servlet path is the container-decoded, normalised path: "/%73im/v1/health" must not slip past a raw-URI prefix check. */
    @Override protected boolean shouldNotFilter(HttpServletRequest req) {
        String path = req.getServletPath() + Objects.toString(req.getPathInfo(), "");
        return !(path.equals(prefix) || path.startsWith(prefix + "/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String value = req.getHeader(header);
        // digest both sides so the constant-time compare does not leak the secret's length
        if (value == null || !MessageDigest.isEqual(expectedDigest, sha256(value))) {
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            challenge(res);
            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
            res.getWriter().write("{\"error\":\"unauthorized\"}");
            return;
        }
        chain.doFilter(req, res);
    }

    /** Hook for scheme-specific 401 headers. */
    void challenge(HttpServletResponse res) {}

    private static byte[] sha256(String s) {
        try { return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
