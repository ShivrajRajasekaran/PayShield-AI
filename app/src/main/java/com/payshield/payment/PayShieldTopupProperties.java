package com.payshield.payment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Unset (or non-positive) values fall back to the defaults: 15-minute intents, ₹1.00 – ₹10,000.00. */
@ConfigurationProperties("payshield.topup")
public record PayShieldTopupProperties(Duration intentTtl, long minPaise, long maxPaise) {
    public PayShieldTopupProperties {
        if (intentTtl == null || !intentTtl.isPositive()) intentTtl = Duration.ofMinutes(15);
        if (minPaise <= 0) minPaise = 100;
        if (maxPaise <= 0) maxPaise = 1_000_000;
        if (minPaise > maxPaise) throw new IllegalArgumentException("payshield.topup.min-paise must not exceed max-paise");
    }
}
