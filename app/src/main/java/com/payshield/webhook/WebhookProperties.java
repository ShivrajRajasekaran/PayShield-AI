package com.payshield.webhook;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code secrets}: current and next (rotation); blank entries (an unset _NEXT) are dropped. Fails startup when none is usable.
 * {@code rejectionRetention}: how long refused deliveries are kept (anyone can create them, so they must not accumulate).
 */
@ConfigurationProperties("payshield.webhook")
public record WebhookProperties(List<String> secrets, Duration tolerance, int maxBodyBytes, Duration rejectionRetention) {
    public WebhookProperties {
        secrets = secrets == null ? List.of() : secrets.stream().filter(s -> s != null && !s.isBlank()).toList();
        if (secrets.isEmpty() || secrets.stream().anyMatch(s -> s.length() < 32))
            throw new IllegalStateException("PAYSHIELD_WEBHOOK_SECRET must be set (>= 32 chars)");
        if (tolerance == null) tolerance = Duration.ofSeconds(300);
        if (maxBodyBytes <= 0) maxBodyBytes = 65_536;
        if (rejectionRetention == null) rejectionRetention = Duration.ofDays(7);
    }
}
