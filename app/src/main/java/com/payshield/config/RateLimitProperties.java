package com.payshield.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code payshield.rate-limit.*}: per-client request budgets for the JSON API (per signed-in user, else per client address).
 * Off by default (tests drive many calls per user); the prod profile turns it on. Webhooks are exempt: they are
 * HMAC-authenticated and a throttled provider retry would only delay a verified payment.
 */
@ConfigurationProperties("payshield.rate-limit")
public record RateLimitProperties(boolean enabled, int apiPerMinute, int writesPerMinute) {
    public RateLimitProperties {
        if (apiPerMinute <= 0) apiPerMinute = 120;
        if (writesPerMinute <= 0) writesPerMinute = 30;
    }
}
