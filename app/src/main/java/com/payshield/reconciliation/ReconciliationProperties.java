package com.payshield.reconciliation;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code escalateAfter}: the operational SLA, measured from case opening; past it an unresolved case is escalated for a
 * person while automatic checks continue at the backoff cap. The 5 s interval is simulator pacing, not a provider policy.
 */
@ConfigurationProperties("payshield.reconciliation")
public record ReconciliationProperties(boolean enabled, Duration interval, int batchSize, Duration lease,
                                       Duration backoffInitial, Duration backoffMax, Duration escalateAfter) {
    public ReconciliationProperties {
        if (interval == null) interval = Duration.ofSeconds(5);
        if (batchSize <= 0) batchSize = 20;
        if (lease == null) lease = Duration.ofSeconds(30);
        if (backoffInitial == null) backoffInitial = Duration.ofSeconds(5);
        if (backoffMax == null) backoffMax = Duration.ofMinutes(5);
        if (escalateAfter == null) escalateAfter = Duration.ofMinutes(30);
    }

    /** initial × 2^retry, capped at {@code backoffMax}; the shift is clamped so it cannot overflow. */
    public Duration backoff(int retry) {
        long ms = backoffInitial.toMillis() << Math.min(Math.max(retry, 0), 20);
        return Duration.ofMillis(Math.min(ms, backoffMax.toMillis()));
    }
}
