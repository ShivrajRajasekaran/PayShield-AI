package com.payshield.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.access.RequestMatcherDelegatingAccessDeniedHandler;
import org.springframework.security.web.authentication.DelegatingAuthenticationEntryPoint;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

@Configuration(proxyBeanMethods = false)
public class SecurityConfig {
    static final String WEBHOOKS = "/api/v1/webhooks/*";
    /** Default constructor registers Spring's ProblemDetail mixin (flattens `properties` such as `code`). */
    private static final JacksonJsonHttpMessageConverter PROBLEM_JSON = new JacksonJsonHttpMessageConverter();

    @Bean
    SecurityFilterChain web(HttpSecurity http) throws Exception {
        RequestMatcher api = PathPatternRequestMatcher.withDefaults().matcher("/api/**");
        var deniedHandlers = new LinkedHashMap<RequestMatcher, AccessDeniedHandler>();
        deniedHandlers.put(api, SecurityConfig::apiAccessDenied);
        var pageDenied = new AccessDeniedHandlerImpl();
        return http
            .authorizeHttpRequests(a -> a
                .requestMatchers("/css/**", "/js/**", "/fonts/**", "/img/**", "/webjars/**", "/login", "/error").permitAll()
                .requestMatchers(HttpMethod.POST, WEBHOOKS).permitAll()          // authenticated by HMAC, not session
                .requestMatchers("/actuator/health/**").permitAll()
                .requestMatchers("/admin/**", "/api/v1/admin/**", "/actuator/**").hasRole("ADMIN")
                .requestMatchers("/wallet/**", "/topups/**", "/api/v1/wallet/**", "/api/v1/topups/**", "/api/v1/client-health/**").hasRole("CUSTOMER")
                .anyRequest().authenticated())
            .formLogin(f -> f.loginPage("/login").defaultSuccessUrl("/", true).permitAll())
            .logout(l -> l.logoutSuccessUrl("/login?logout"))
            .csrf(c -> c.ignoringRequestMatchers(                                  // ONLY webhook POSTs
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, WEBHOOKS)))
            // fetch() would silently follow a 302 to /login, so the API answers 401 / 403 ProblemDetail instead.
            // Explicit delegates: with defaultAuthenticationEntryPointFor, Security 7 sends unmatched paths to the FIRST
            // registered entry point (pages got 401 instead of the login redirect).
            .exceptionHandling(e -> e
                .authenticationEntryPoint(DelegatingAuthenticationEntryPoint.builder()
                    .addEntryPointFor(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), api)
                    .defaultEntryPoint(new LoginUrlAuthenticationEntryPoint("/login"))
                    .build())
                // Pages: a stale form token (expired session on sign-in/sign-out) goes back to sign-in; other denials stay 403.
                .accessDeniedHandler(new RequestMatcherDelegatingAccessDeniedHandler(deniedHandlers, (request, response, ex) -> {
                    if (ex instanceof CsrfException) response.sendRedirect(request.getContextPath() + "/login?expired");
                    else pageDenied.handle(request, response, ex);
                })))
            .headers(h -> h
                .contentSecurityPolicy(csp -> csp.policyDirectives(
                    "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; "
                    + "connect-src 'self'; object-src 'none'; frame-ancestors 'none'; form-action 'self'; base-uri 'self'"))
                .referrerPolicy(r -> r.policy(ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                .frameOptions(f -> f.deny()))
            .build();
    }

    @Bean PasswordEncoder passwordEncoder() { return PasswordEncoderFactories.createDelegatingPasswordEncoder(); }

    /** CSRF rejections (incl. an expired session's stale token) tell api.js to send the user to /login?expired. */
    private static void apiAccessDenied(HttpServletRequest request, HttpServletResponse response, AccessDeniedException ex)
            throws IOException {
        var problem = ex instanceof CsrfException
            ? problem("CSRF_INVALID", "Your session has expired. Sign in again to continue.")
            : problem("FORBIDDEN", "You do not have access to this resource.");
        response.setStatus(HttpStatus.FORBIDDEN.value());
        PROBLEM_JSON.write(problem, MediaType.APPLICATION_PROBLEM_JSON, new ServletServerHttpResponse(response));
    }

    private static ProblemDetail problem(String code, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, detail);
        problem.setType(URI.create("urn:payshield:problem:" + code));
        problem.setProperty("code", code);
        return problem;
    }
}
