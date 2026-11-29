package com.payshield.common.web;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.Problems;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Per-client budgets for {@code /api/**} (webhooks excluded): {@code apiPerMinute} for every call and a tighter
 * {@code writesPerMinute} for state-changing ones. Over budget is a 429 ProblemDetail with {@code Retry-After}. The key is the
 * signed-in user (never the email), else the client address as resolved behind the platform's proxy. Registered in the
 * security chain after authentication; not a bean, so Boot does not also install it as a servlet filter.
 */
public final class ApiRateLimitFilter extends OncePerRequestFilter {
    private final FixedWindowRateLimiter all, writes;

    public ApiRateLimitFilter(int apiPerMinute, int writesPerMinute, Clock clock) {
        this.all = new FixedWindowRateLimiter(apiPerMinute, Duration.ofMinutes(1), clock);
        this.writes = new FixedWindowRateLimiter(writesPerMinute, Duration.ofMinutes(1), clock);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.startsWith("/api/") || path.startsWith("/api/v1/webhooks/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = clientKey(request);
        Optional<Duration> wait = all.tryAcquire(key);
        if (wait.isEmpty() && !isSafe(request.getMethod())) wait = writes.tryAcquire(key);
        if (wait.isPresent()) {
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, Math.ceilDiv(wait.get().toMillis(), 1000))));
            Problems.write(response, Problems.of(ErrorCode.RATE_LIMITED, "Too many requests. Please wait a moment and try again."));
            return;
        }
        chain.doFilter(request, response);
    }

    /** A signed-in principal's name is its customer id (CustomerPrincipal.getUsername), never the email. */
    private static String clientKey(HttpServletRequest request) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) return "user:" + auth.getName();
        return "addr:" + request.getRemoteAddr();
    }

    private static boolean isSafe(String method) {
        return HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method) || HttpMethod.OPTIONS.matches(method);
    }
}
