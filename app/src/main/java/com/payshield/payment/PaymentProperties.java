package com.payshield.payment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Unset (or non-positive) values fall back to the defaults. {@code unknownRecheck}: when an indeterminate initiation or a
 * failed credit is due for another look; {@code notFoundGrace}: how long after creating an attempt a provider 404 is still
 * treated as lag rather than "never received".
 */
@ConfigurationProperties("payshield.payment")
public record PaymentProperties(Duration confirmationDeadline, Duration statusCheckCooldown, Duration unknownRecheck, Duration notFoundGrace) {
    public PaymentProperties {
        confirmationDeadline = orDefault(confirmationDeadline, Duration.ofSeconds(60));
        statusCheckCooldown = orDefault(statusCheckCooldown, Duration.ofSeconds(5));
        unknownRecheck = orDefault(unknownRecheck, Duration.ofSeconds(5));
        notFoundGrace = orDefault(notFoundGrace, Duration.ofSeconds(10));
    }

    private static Duration orDefault(Duration d, Duration fallback) { return d == null || !d.isPositive() ? fallback : d; }
}
