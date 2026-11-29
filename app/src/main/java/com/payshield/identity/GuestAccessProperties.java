package com.payshield.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code payshield.guest-access.*}: the public demo's one-click "Try the demo". Off by default; the prod profile turns it on.
 * Budgets bound how fast anyone can create accounts (storage on a free database is finite).
 */
@ConfigurationProperties("payshield.guest-access")
public record GuestAccessProperties(boolean enabled, int perClientPerHour, int totalPerHour) {
    public GuestAccessProperties {
        if (perClientPerHour <= 0) perClientPerHour = 5;
        if (totalPerHour <= 0) totalPerHour = 300;
    }
}
