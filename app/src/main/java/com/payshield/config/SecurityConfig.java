package com.payshield.config;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.Problems;
import com.payshield.common.web.ApiRateLimitFilter;
import com.payshield.identity.LoginThrottle;
import java.time.Clock;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import com.payshield.identity.LoginThrottleFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.access.RequestMatcherDelegatingAccessDeniedHandler;
import org.springframework.security.web.authentication.DelegatingAuthenticationEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

@Configuration(proxyBeanMethods = false)
public class SecurityConfig {
    static final String WEBHOOKS = "/api/v1/webhooks/*";
    /** Strict for every app page; the API docs UI alone also allows inline STYLES (Swagger UI sets style attributes). */
    static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; "
        + "connect-src 'self'; object-src 'none'; frame-ancestors 'none'; form-action 'self'; base-uri 'self'";
    static final String DOCS_UI_CSP = CSP.replace("style-src 'self';", "style-src 'self' 'unsafe-inline';");
    /** Top-up pages with Razorpay on: its Checkout script, the payment frame it opens, and its telemetry/assets. Still no inline script. */
    static final String CHECKOUT_CSP = CSP
        .replace("script-src 'self';", "script-src 'self' https://checkout.razorpay.com;")
        .replace("img-src 'self' data:;", "img-src 'self' data: https://*.razorpay.com;")
        .replace("connect-src 'self';", "connect-src 'self' https://*.razorpay.com; frame-src https://api.razorpay.com https://checkout.razorpay.com;");

    @Bean
    SecurityFilterChain web(HttpSecurity http, LoginThrottle throttle, RateLimitProperties limits, Clock clock,
                            @org.springframework.beans.factory.annotation.Value("${payshield.provider.razorpay.enabled:false}") boolean razorpay)
            throws Exception {
        var loginThrottle = new LoginThrottleFilter(throttle);   // brute-force brake on POST /login (after CSRF, before the password check)
        // per-client API budgets (prod): after authorisation, so an anonymous flood is refused before it costs a budget lookup
        if (limits.enabled())
            http.addFilterAfter(new ApiRateLimitFilter(limits.apiPerMinute(), limits.writesPerMinute(), clock), AuthorizationFilter.class);
        // Machine clients (fetch, scrapers): 401/403 ProblemDetail, never a 302 to the HTML sign-in page.
        RequestMatcher api = new OrRequestMatcher(PathPatternRequestMatcher.withDefaults().matcher("/api/**"),
                                                  PathPatternRequestMatcher.withDefaults().matcher("/actuator/**"),
                                                  PathPatternRequestMatcher.withDefaults().matcher("/v3/api-docs/**"));
        RequestMatcher docsUi = new OrRequestMatcher(PathPatternRequestMatcher.withDefaults().matcher("/swagger-ui/**"),
                                                     PathPatternRequestMatcher.withDefaults().matcher("/swagger-ui.html"));
        // only when Razorpay is on, and only the top-up pages: everywhere else keeps the strict policy
        RequestMatcher checkoutPages = razorpay ? PathPatternRequestMatcher.withDefaults().matcher("/topups/**") : request -> false;
        var deniedHandlers = new LinkedHashMap<RequestMatcher, AccessDeniedHandler>();
        deniedHandlers.put(api, SecurityConfig::apiAccessDenied);
        var pageDenied = new AccessDeniedHandlerImpl();
        return http
            .authorizeHttpRequests(a -> a
                .requestMatchers("/css/**", "/js/**", "/fonts/**", "/img/**", "/webjars/**", "/login", "/error").permitAll()
                // prod asset chain: ES modules live under a per-build prefix (/{version}/js/...) so relative imports keep it
                .requestMatchers("/{version:[0-9a-z]+}/js/**").permitAll()
                .requestMatchers(HttpMethod.POST, WEBHOOKS).permitAll()          // authenticated by HMAC, not session
                .requestMatchers(HttpMethod.POST, "/demo/guest").permitAll()     // public demo (CSRF still required; 404 when disabled)
                .requestMatchers("/actuator/health/**").permitAll()
                .requestMatchers("/admin/**", "/api/v1/admin/**", "/actuator/**").hasRole("ADMIN")
                .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").hasRole("ADMIN")   // API docs: admins only
                .requestMatchers("/wallet/**", "/topups/**", "/api/v1/wallet/**", "/api/v1/topups/**", "/api/v1/client-health/**").hasRole("CUSTOMER")
                .anyRequest().authenticated())
            .formLogin(f -> f.loginPage("/login").permitAll()
                .successHandler(loginThrottle.successHandler("/")).failureHandler(loginThrottle.failureHandler()))
            .addFilterBefore(loginThrottle, UsernamePasswordAuthenticationFilter.class)
            .logout(l -> l.logoutSuccessUrl("/login?logout"))
            .csrf(c -> c.ignoringRequestMatchers(                                  // ONLY webhook POSTs
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, WEBHOOKS)))
            // fetch() would silently follow a 302 to /login, so the API answers 401 / 403 ProblemDetail instead.
            // Explicit delegates: with defaultAuthenticationEntryPointFor, Security 7 sends unmatched paths to the FIRST
            // registered entry point (pages got 401 instead of the login redirect).
            .exceptionHandling(e -> e
                .authenticationEntryPoint(DelegatingAuthenticationEntryPoint.builder()
                    .addEntryPointFor((request, response, ex) ->
                        Problems.write(response, Problems.of(ErrorCode.UNAUTHENTICATED, "Sign in to continue.")), api)
                    .defaultEntryPoint(new LoginUrlAuthenticationEntryPoint("/login"))
                    .build())
                // Pages: a stale form token (expired session on sign-in/sign-out) goes back to sign-in; other denials stay 403.
                .accessDeniedHandler(new RequestMatcherDelegatingAccessDeniedHandler(deniedHandlers, (request, response, ex) -> {
                    if (ex instanceof CsrfException) response.sendRedirect(request.getContextPath() + "/login?expired");
                    else pageDenied.handle(request, response, ex);
                })))
            // exactly ONE Content-Security-Policy per response: two headers would be intersected by the browser
            .headers(h -> h
                .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(docsUi, new StaticHeadersWriter("Content-Security-Policy", DOCS_UI_CSP)))
                .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(checkoutPages, new StaticHeadersWriter("Content-Security-Policy", CHECKOUT_CSP)))
                .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(new NegatedRequestMatcher(new OrRequestMatcher(docsUi, checkoutPages)),
                                                                          new StaticHeadersWriter("Content-Security-Policy", CSP)))
                .referrerPolicy(r -> r.policy(ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                .frameOptions(f -> f.deny()))
            .build();
    }

    @Bean PasswordEncoder passwordEncoder() { return PasswordEncoderFactories.createDelegatingPasswordEncoder(); }

    /** CSRF rejections (incl. an expired session's stale token) tell api.js to send the user to /login?expired. */
    private static void apiAccessDenied(HttpServletRequest request, HttpServletResponse response, AccessDeniedException ex)
            throws IOException {
        Problems.write(response, ex instanceof CsrfException
            ? Problems.of(ErrorCode.CSRF_INVALID, "Your session has expired. Sign in again to continue.")
            : Problems.of(ErrorCode.FORBIDDEN, "You do not have access to this resource."));
    }
}
