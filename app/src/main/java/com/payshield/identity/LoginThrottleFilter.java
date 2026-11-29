package com.payshield.identity;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Applies {@link LoginThrottle} to {@code POST /login}: a throttled username is sent to {@code /login?locked} BEFORE its
 * password is checked, so guessing stops even when the guess would be right. Registered only inside the security chain
 * (deliberately not a bean, so Boot does not also install it as a servlet filter).
 */
public final class LoginThrottleFilter extends OncePerRequestFilter {
    static final String USERNAME = "username";
    private final LoginThrottle throttle;

    public LoginThrottleFilter(LoginThrottle throttle) { this.throttle = throttle; }

    private static final RequestMatcher LOGIN = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/login");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) { return !LOGIN.matches(request); }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (throttle.lockedFor(request.getParameter(USERNAME)).isPresent()) {
            response.sendRedirect(request.getContextPath() + "/login?locked");
            return;
        }
        chain.doFilter(request, response);
    }

    /** {@code /login?error} as before, and the failure counted against the submitted username. */
    public AuthenticationFailureHandler failureHandler() {
        var delegate = new SimpleUrlAuthenticationFailureHandler("/login?error");
        return (HttpServletRequest request, HttpServletResponse response, AuthenticationException e) -> {
            throttle.recordFailure(request.getParameter(USERNAME));
            delegate.onAuthenticationFailure(request, response, e);
        };
    }

    /** The configured landing page as before, and the username's failure history forgotten. */
    public AuthenticationSuccessHandler successHandler(String defaultTargetUrl) {
        var delegate = new SimpleUrlAuthenticationSuccessHandler(defaultTargetUrl);
        delegate.setAlwaysUseDefaultTargetUrl(true);
        return (HttpServletRequest request, HttpServletResponse response, Authentication auth) -> {
            throttle.recordSuccess(request.getParameter(USERNAME));
            delegate.onAuthenticationSuccess(request, response, auth);
        };
    }
}
